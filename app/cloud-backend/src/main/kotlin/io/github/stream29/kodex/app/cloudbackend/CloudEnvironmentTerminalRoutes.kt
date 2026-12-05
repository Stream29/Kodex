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
import io.github.stream29.kodex.rpc.contract.http.BusinessCaller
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
import kotlin.time.Clock
import kotlin.time.Duration.Companion.seconds
import kotlin.uuid.ExperimentalUuidApi
import kotlin.uuid.Uuid

private val terminalRoutesLogger = KotlinLogging.logger {}

@OptIn(ExperimentalUuidApi::class)
internal fun CloudBusinessRoutes.registerEnvironmentTerminalDomains(
    hub: EnvironmentConnectionHub,
    terminalStore: EnvironmentTerminalStore,
) {
    suspend fun CloudBusinessCall.verifyAgentCliLive() {
        if (identity.caller == BusinessCaller.AgentCli && identity.credential?.verify?.invoke() != true) {
            rejectBusiness(UNAUTHENTICATED)
        }
    }

    unary(G.spawnEnvironmentTerminal) { _, body ->
        verifyAgentCliLive()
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
        val initialBytes = out.output.encodeToByteArray()
        val totalBytes = maxOf(out.totalBytes, initialBytes.size.toULong())
        val isRunning = out.running && out.sessionId != null
        val generation = ownerSession?.generation ?: descriptor.connectionGeneration ?: hub.activeGeneration(descriptor.environmentId) ?: ConnectionGeneration(1L)
        if (isRunning && ownerSession == null) rejectBusiness(UNAVAILABLE)
        val summary = terminalStore.register(
            EnvironmentTerminalRegistration(
                environmentId = descriptor.environmentId,
                environmentName = hub.resolveEnvironmentName(descriptor.environmentId),
                generation = generation,
                agentId = identity.host?.agentId,
                sessionId = if (isRunning) out.sessionId!! else 0,
                registrationNonce = if (isRunning) out.registrationNonce ?: Uuid.random().toString() else "",
                name = body.name?.takeIf { it.isNotBlank() } ?: body.command,
                command = body.command,
                cwd = body.cwd,
                shell = body.shell,
                initialBytes = initialBytes,
                initialTotalByteCount = totalBytes,
                ttlSeconds = if (isRunning) body.ttlSeconds else null,
            ),
        )
        val finalSummary = if (isRunning) summary else terminalStore.markExitedByRef(summary.ref, out.exitCode ?: 0) ?: summary
        out.toTerminalResult(finalSummary, totalBytes, initialBytes.size)
    }

    unary(G.listEnvironmentTerminals) { _, body ->
        verifyAgentCliLive()
        val envId = body.environmentName?.let { resolveEnvironmentDescriptor(hub, it, identity, requireOnline = false).environmentId }
        terminalStore.list(envId, body.agentId)
    }

    stream(G.listEnvironmentTerminalsFlow) { _, body ->
        verifyAgentCliLive()
        val envId = body.environmentName?.let { resolveEnvironmentDescriptor(hub, it, identity, requireOnline = false).environmentId }
        terminalStore.observeList(envId, body.agentId)
    }

    unary(G.getEnvironmentTerminalDetails) { p, _ ->
        verifyAgentCliLive()
        terminalStore.get(p.ref) ?: rejectBusiness(SHELL_NOT_REGISTERED)
    }

    unary(G.readEnvironmentTerminalOutput) { p, body ->
        verifyAgentCliLive()
        when (val res = terminalStore.readOutput(p.ref, body.offset, body.limit)) {
            ReadTerminalResult.NotFound -> rejectBusiness(SHELL_NOT_REGISTERED)
            ReadTerminalResult.NotRetained -> rejectBusiness(OUTPUT_NOT_RETAINED)
            is ReadTerminalResult.OffsetOutOfRange -> rejectBusiness(OFFSET_OUT_OF_RANGE)
            is ReadTerminalResult.Chunk -> res.slice
        }
    }

    stream(G.followEnvironmentTerminalOutput) { p, _ ->
        verifyAgentCliLive()
        when (terminalStore.readOutput(p.ref, p.offset, 0u)) {
            ReadTerminalResult.NotFound -> rejectBusiness(SHELL_NOT_REGISTERED)
            ReadTerminalResult.NotRetained -> rejectBusiness(OUTPUT_NOT_RETAINED)
            is ReadTerminalResult.OffsetOutOfRange -> rejectBusiness(OFFSET_OUT_OF_RANGE)
            is ReadTerminalResult.Chunk -> Unit
        }
        terminalStore.followOutput(p.ref, p.offset)
    }

    unary(G.writeEnvironmentTerminal) { p, body ->
        verifyAgentCliLive()
        if (body.yieldTimeMs < 0L) rejectBusiness(INVALID_REQUEST)
        val summary = terminalStore.get(p.ref) ?: rejectBusiness(SHELL_NOT_REGISTERED)
        if (summary.status != EnvironmentTerminalStatus.Running) rejectBusiness(SHELL_STDIN_CLOSED)
        val envId = EnvironmentId(summary.environmentId)
        val live = synchronized(hub.stateLock) { hub.liveSessions[envId]?.takeIf { !it.closed } } ?: rejectBusiness(UNAVAILABLE)
        val gateway = RemoteEnvironmentExecutionGateway(hub, envId, summary.agentId ?: identity.host?.agentId, identity.host?.invocationId)
        val result = daemon {
            gateway.writeStdinOnSession(
                session = live,
                operation = EnvironmentOperation.WriteStdin(
                    sessionId = summary.sessionId,
                    registrationNonce = summary.registrationNonce,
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
        val nextOffset = maxOf(latest.totalByteCount, out.totalBytes)
        out.toTerminalResult(latest, nextOffset, out.output.encodeToByteArray().size)
    }

    stream(G.awaitEnvironmentTerminals) { _, body ->
        verifyAgentCliLive()
        if (body.refs.isEmpty() || body.refs.size > 64 || body.timeoutMs !in 0L..900_000L) rejectBusiness(INVALID_REQUEST)
        for (ref in body.refs.distinct()) terminalStore.get(ref) ?: rejectBusiness(SHELL_NOT_REGISTERED)
        terminalStore.awaitTerminals(body.refs, body.timeoutMs)
    }

    unary(G.killEnvironmentTerminal) { p, _ ->
        verifyAgentCliLive()
        val summary = terminalStore.get(p.ref) ?: rejectBusiness(SHELL_NOT_REGISTERED)
        if (summary.status != EnvironmentTerminalStatus.Running) return@unary
        val envId = EnvironmentId(summary.environmentId)
        val live = synchronized(hub.stateLock) { hub.liveSessions[envId]?.takeIf { !it.closed } } ?: rejectBusiness(UNAVAILABLE)
        val gateway = RemoteEnvironmentExecutionGateway(hub, envId, summary.agentId ?: identity.host?.agentId, identity.host?.invocationId)
        val result = daemon {
            gateway.closeShellSessionOnSession(
                session = live,
                operation = EnvironmentOperation.CloseShellSession(summary.sessionId, summary.registrationNonce),
            )
        }
        when (result) {
            is RemoteExecutionResult.Failure -> throw mapShellFailure(result.state)
            is RemoteExecutionResult.Success -> terminalStore.markExitedByRef(p.ref, result.value.exitCode ?: -1)
        }
        return@unary
    }
}

private fun tokenBudget(maxOutputTokens: UInt?): Int =
    (maxOutputTokens?.toLong() ?: UnifiedExecDefaultMaxOutputTokens).coerceAtMost(Int.MAX_VALUE.toLong()).toInt()

private fun EnvironmentOperationResult.ShellOutput.toTerminalResult(
    summary: io.github.stream29.kodex.rpc.models.EnvironmentTerminalSummary,
    nextOffset: ULong,
    renderedSize: Int,
): EnvironmentTerminalOutputResult = EnvironmentTerminalOutputResult(
    ref = summary.ref,
    environmentId = summary.environmentId,
    environmentName = summary.environmentName,
    status = summary.status,
    exitCode = summary.exitCode ?: exitCode,
    output = output,
    nextOffset = nextOffset,
    totalByteCount = nextOffset,
    originalTokenCount = originalTokenCount?.toUInt(),
    truncated = originalTokenCount != null && totalBytes > renderedSize.toULong(),
)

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
) = scope.launch(CoroutineName("cloud-env-terminal-lease-reaper")) {
    while (isActive) {
        delay(1.seconds)
        try {
            for (summary in terminalStore.dueExpiredLeases(clock.now())) {
                val envId = EnvironmentId(summary.environmentId)
                val live = synchronized(hub.stateLock) { hub.liveSessions[envId]?.takeIf { !it.closed } }
                var exitCode = -1
                if (live != null && summary.sessionId > 0 && summary.registrationNonce.isNotEmpty()) {
                    val res = runCatching {
                        RemoteEnvironmentExecutionGateway(hub, envId).closeShellSessionOnSession(
                            live,
                            EnvironmentOperation.CloseShellSession(summary.sessionId, summary.registrationNonce),
                        )
                    }.getOrNull()
                    if (res is RemoteExecutionResult.Success && res.value.exitCode != null) exitCode = res.value.exitCode!!
                }
                terminalStore.markExitedByRef(summary.ref, exitCode)
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Throwable) {
            terminalRoutesLogger.warn(failure) { "Environment terminal lease reaper failed" }
        }
    }
}
