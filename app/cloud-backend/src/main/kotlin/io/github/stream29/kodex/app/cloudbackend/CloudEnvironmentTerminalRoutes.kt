@file:OptIn(kotlin.time.ExperimentalTime::class)

package io.github.stream29.kodex.app.cloudbackend

import io.github.oshai.kotlinlogging.KotlinLogging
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
import io.github.stream29.kodex.rpc.models.EnvironmentTerminalStatus
import io.github.stream29.kodex.tool.unifiedexec.UnifiedExecDefaultMaxOutputTokens
import io.github.stream29.kodex.tool.unifiedexec.UnifiedExecMaximumYieldTimeMillis
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineName
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonElement
import kotlin.time.Clock
import kotlin.time.Duration.Companion.seconds

private val terminalRoutesLogger = KotlinLogging.logger {}

internal fun CloudBusinessRoutes.registerEnvironmentTerminalDomains(
    hub: EnvironmentConnectionHub,
    terminalStore: EnvironmentTerminalStore,
) {
    unary(G.spawnEnvironmentTerminal) { _, body ->
        if (body.command.isBlank() || body.yieldTimeMs < 0L || (body.ttlSeconds != null && body.ttlSeconds!! <= 0L)) {
            rejectBusiness(INVALID_REQUEST)
        }
        val descriptor = resolveEnvironmentDescriptor(hub, body.environmentName, identity, requireOnline = true)
        val gateway = RemoteEnvironmentExecutionGateway(hub, descriptor.environmentId, identity.host?.agentId, identity.host?.invocationId)
        val (result, ownerSession) = daemon {
            gateway.execCommandWithSession(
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
        }
        val out = when (result) {
            is RemoteExecutionResult.Failure -> throw mapShellFailure(result.state)
            is RemoteExecutionResult.Success -> result.value
        }
        val initialBytes = out.initialTerminalSourceBytes()
        val totalBytes = out.totalBytes
        val isRunning = out.running
        val generation = ownerSession?.generation ?: descriptor.connectionGeneration ?: hub.activeGeneration(descriptor.environmentId) ?: ConnectionGeneration(1L)
        val sessionId = if (isRunning) out.sessionId ?: rejectBusiness(UNAVAILABLE) else 0
        val nonce = if (isRunning) out.registrationNonce?.takeIf { it.isNotEmpty() } ?: rejectBusiness(UNAVAILABLE) else ""
        if (isRunning && ownerSession == null) rejectBusiness(UNAVAILABLE)
        val summary = terminalStore.register(
            EnvironmentTerminalRegistration(
                environmentId = descriptor.environmentId,
                environmentName = hub.resolveEnvironmentName(descriptor.environmentId),
                generation = generation,
                agentId = identity.host?.agentId,
                sessionId = sessionId,
                registrationNonce = nonce,
                name = body.name?.takeIf { it.isNotBlank() } ?: body.command,
                command = body.command,
                cwd = body.cwd,
                shell = body.shell,
                initialBytes = initialBytes,
                initialTotalByteCount = totalBytes,
                ttlSeconds = if (isRunning) body.ttlSeconds else null,
            ),
        )
        val finalSummary = if (isRunning) summary else (
            out.exitCode?.let { terminalStore.markExitedByRef(summary.ref, it) }
                ?: terminalStore.markDisconnectedByRef(summary.ref)
            ) ?: rejectBusiness(SHELL_NOT_REGISTERED)
        out.toTerminalResult(finalSummary)
    }

    unary(G.listEnvironmentTerminals) { _, body ->
        val envId = body.environmentName?.let { resolveEnvironmentDescriptor(hub, it, identity, requireOnline = false).environmentId }
        terminalStore.list(envId, body.agentId)
    }

    stream(G.listEnvironmentTerminalsFlow) { _, body ->
        val envId = body.environmentName?.let { resolveEnvironmentDescriptor(hub, it, identity, requireOnline = false).environmentId }
        terminalStore.observeList(envId, body.agentId)
    }

    unary(G.getEnvironmentTerminalDetails) { p, _ ->
        terminalStore.get(p.ref) ?: rejectBusiness(SHELL_NOT_REGISTERED)
    }

    unary(G.readEnvironmentTerminalOutput) { p, body ->
        when (val res = terminalStore.readOutput(p.ref, body.offset, body.limit)) {
            ReadTerminalResult.NotFound -> rejectBusiness(SHELL_NOT_REGISTERED)
            ReadTerminalResult.NotRetained -> rejectBusiness(OUTPUT_NOT_RETAINED)
            is ReadTerminalResult.OffsetOutOfRange -> rejectBusiness(OFFSET_OUT_OF_RANGE)
            is ReadTerminalResult.Chunk -> res.slice
        }
    }

    stream(G.followEnvironmentTerminalOutput) { p, _ ->
        when (terminalStore.readOutput(p.ref, p.offset, 0u)) {
            ReadTerminalResult.NotFound -> rejectBusiness(SHELL_NOT_REGISTERED)
            ReadTerminalResult.NotRetained -> rejectBusiness(OUTPUT_NOT_RETAINED)
            is ReadTerminalResult.OffsetOutOfRange -> rejectBusiness(OFFSET_OUT_OF_RANGE)
            is ReadTerminalResult.Chunk -> Unit
        }
        terminalStore.followOutput(p.ref, p.offset)
    }

    unary(G.writeEnvironmentTerminal) { p, body ->
        if (body.yieldTimeMs < 0L) rejectBusiness(INVALID_REQUEST)
        val summary = terminalStore.get(p.ref) ?: rejectBusiness(SHELL_NOT_REGISTERED)
        if (summary.status != EnvironmentTerminalStatus.Running) rejectBusiness(SHELL_STDIN_CLOSED)
        val binding = terminalStore.runningBinding(p.ref) ?: rejectBusiness(SHELL_STDIN_CLOSED)
        val envId = binding.environmentId
        val live = hub.liveOwner(binding) ?: rejectBusiness(UNAVAILABLE)
        val gateway = RemoteEnvironmentExecutionGateway(hub, envId, summary.agentId ?: identity.host?.agentId, identity.host?.invocationId)
        val result = daemon {
            gateway.writeStdinOnSession(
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
        }
        val out = when (result) {
            is RemoteExecutionResult.Failure -> throw mapShellFailure(result.state, defaultError = SHELL_STDIN_CLOSED)
            is RemoteExecutionResult.Success -> result.value
        }
        if (body.closeInput) terminalStore.markStdinClosed(p.ref)
        val latest = if (!out.running && out.exitCode != null) {
            terminalStore.markExitedByRef(p.ref, out.exitCode!!) ?: summary
        } else {
            terminalStore.get(p.ref) ?: summary
        }
        out.toTerminalResult(latest)
    }

    unary(G.killEnvironmentTerminal) { p, _ ->
        val summary = terminalStore.get(p.ref) ?: rejectBusiness(SHELL_NOT_REGISTERED)
        if (summary.status != EnvironmentTerminalStatus.Running) return@unary
        val binding = terminalStore.runningBinding(p.ref) ?: return@unary
        val envId = binding.environmentId
        val live = hub.liveOwner(binding) ?: rejectBusiness(UNAVAILABLE)
        val gateway = RemoteEnvironmentExecutionGateway(hub, envId, summary.agentId ?: identity.host?.agentId, identity.host?.invocationId)
        val result = daemon {
            gateway.closeShellSessionOnSession(
                session = live,
                operation = EnvironmentOperation.CloseShellSession(binding.sessionId, binding.registrationNonce),
            )
        }
        when (result) {
            is RemoteExecutionResult.Failure -> throw mapShellFailure(result.state)
            is RemoteExecutionResult.Success -> {
                val exitCode = result.value.exitCode
                if (exitCode != null) terminalStore.markExitedByRef(p.ref, exitCode)
                else terminalStore.markDisconnectedByRef(p.ref)
            }
        }
        return@unary
    }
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
    identity: CloudBusinessIdentity,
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
    identity.host?.environmentId?.let { boundEnv ->
        val bound = all.firstOrNull { it.environmentId == boundEnv && it.status != EnvironmentStatus.Revoked }
            ?: rejectBusiness(INVALID_ENVIRONMENT_OR_DIRECTORY)
        if (requireOnline && bound.status != EnvironmentStatus.Online) rejectBusiness(UNAVAILABLE)
        return bound
    }
    return all.singleOrNull { it.status == EnvironmentStatus.Online } ?: rejectBusiness(INVALID_ENVIRONMENT_OR_DIRECTORY)
}

private fun mapShellFailure(
    state: RemoteCallState,
    defaultError: io.github.stream29.kodex.backend.http.BusinessErrorCode = UNAVAILABLE,
): BusinessRejected = when (state) {
    is RemoteCallState.FailedToolError -> when (state.code) {
        "SHELL_NOT_REGISTERED", "SESSION_NOT_FOUND" -> BusinessRejected(SHELL_NOT_REGISTERED)
        "SHELL_STDIN_CLOSED", "STDIN_CLOSED" -> BusinessRejected(SHELL_STDIN_CLOSED)
        "INVALID_DIRECTORY", "NOT_DIRECTORY", "INVALID_ENVIRONMENT_OR_DIRECTORY" ->
            BusinessRejected(INVALID_ENVIRONMENT_OR_DIRECTORY)
        else -> BusinessRejected(defaultError)
    }
    else -> BusinessRejected(UNAVAILABLE)
}

internal fun startEnvironmentTerminalLeaseReaper(
    scope: CoroutineScope,
    hub: EnvironmentConnectionHub,
    terminalStore: EnvironmentTerminalStore,
    clock: Clock = Clock.System,
    emitTerminalEvent: (suspend (String, JsonElement) -> Unit)? = null,
) = scope.launch(CoroutineName("cloud-env-terminal-lease-reaper")) {
    while (isActive) {
        delay(1.seconds)
        try {
            if (emitTerminalEvent != null) terminalStore.deliverPendingTerminalEvents(emitTerminalEvent)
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
                if (result !is RemoteExecutionResult.Success) continue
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
