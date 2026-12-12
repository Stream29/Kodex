@file:OptIn(kotlin.time.ExperimentalTime::class)

package io.github.stream29.kodex.app.cloudbackend

import io.github.oshai.kotlinlogging.KotlinLogging
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agenteventbus.AgentControlSubmission
import io.github.stream29.kodex.backend.http.BusinessErrorCode
import io.github.stream29.kodex.backend.http.BusinessErrorCode.*
import io.github.stream29.kodex.env.protocol.EnvironmentDescriptor
import io.github.stream29.kodex.env.protocol.EnvironmentId
import io.github.stream29.kodex.env.protocol.EnvironmentOperation
import io.github.stream29.kodex.env.protocol.EnvironmentStatus
import io.github.stream29.kodex.env.protocol.RemoteCallState
import io.github.stream29.kodex.env.protocol.normalizeOptionalEnvironmentDisplayName
import io.github.stream29.kodex.rpc.contract.http.GlobalBusinessRoutes as G
import io.github.stream29.kodex.rpc.models.EnvironmentTerminalOutputResult
import io.github.stream29.kodex.rpc.models.EnvironmentTerminalRef
import io.github.stream29.kodex.rpc.models.EnvironmentTerminalSpawnRequest
import io.github.stream29.kodex.rpc.models.EnvironmentTerminalStatus
import io.github.stream29.kodex.rpc.models.EnvironmentTerminalSummary
import io.github.stream29.kodex.rpc.models.EnvironmentTerminalWriteRequest
import io.github.stream29.kodex.tool.spawnterminal.SpawnTerminalDefaultMaxOutputTokens
import io.github.stream29.kodex.tool.spawnterminal.truncateSpawnTerminalOutputToTokenBudget
import io.github.stream29.kodex.utils.shellclient.renderedBytes
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineName
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.time.Clock
import kotlin.time.Duration.Companion.seconds

private val terminalRoutesLogger = KotlinLogging.logger {}
private val BestEffortKillTimeout = 3.seconds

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
        if (body.command.isBlank() || body.timeoutSeconds < 0L || (body.ttlSeconds != null && body.ttlSeconds!! <= 0L)) {
            rejectBusiness(INVALID_REQUEST)
        }
        val descriptor = resolveEnvironmentDescriptor(hub, body.environmentName, host, requireOnline = true)
        val resolvedShell = hub.resolveShell(descriptor.environmentId, body.shell)
        val ref = EnvironmentTerminalRef.random()
        val initialSummary = terminalStore.createPendingRunning(
            ref = ref,
            environmentId = descriptor.environmentId,
            environmentName = hub.resolveEnvironmentName(descriptor.environmentId),
            agentId = host?.agentId,
            name = body.name?.takeIf { it.isNotBlank() } ?: body.command,
            command = body.command,
            cwd = body.cwd,
            shell = resolvedShell.name,
            ttlSeconds = body.ttlSeconds,
            notifyOnExit = body.notifyOnExit,
        )
        val gateway = RemoteEnvironmentExecutionGateway(hub, descriptor.environmentId, host?.agentId, host?.invocationId)
        val result = gateway.spawnTerminal(
            EnvironmentOperation.SpawnTerminal(
                terminalId = ref,
                command = body.command,
                workingDirectory = body.cwd,
                shellSpec = resolvedShell,
                login = body.login,
                tty = body.tty,
            ),
        )
        if (result is RemoteExecutionResult.Failure) {
            if (result.state !is RemoteCallState.FailedDisconnectedUnknownOutcome) {
                withContext(NonCancellable) {
                    terminalStore.rollbackSpawn(ref, descriptor.environmentId, host?.agentId)
                }
            }
            throw mapShellFailure(result.state)
        }
        if (body.timeoutSeconds > 0L) {
            withTimeoutOrNull(body.timeoutSeconds.seconds) {
                terminalStore.observe(ref).first { it == null || it.status != EnvironmentTerminalStatus.Running }
            }
        }
        return buildTerminalOutputResult(terminalStore, ref, initialSummary, body.maxOutputTokens)
    }

    suspend fun list(environmentName: String?, agentId: AgentId? = null) =
        terminalStore.list(
            environmentName?.let { resolveEnvironmentDescriptor(hub, it, null, requireOnline = false).environmentId },
            agentId,
        )

    fun observeList(environmentName: String?, agentId: AgentId?) =
        terminalStore.observeList(
            environmentName?.let { resolveEnvironmentDescriptor(hub, it, null, requireOnline = false).environmentId },
            agentId,
        )

    suspend fun details(ref: EnvironmentTerminalRef) = terminalStore.get(ref) ?: rejectBusiness(SHELL_NOT_REGISTERED)

    suspend fun read(ref: EnvironmentTerminalRef, offset: ULong, limit: UInt) =
        when (val res = terminalStore.readOutput(ref, offset, limit)) {
            ReadTerminalResult.NotFound -> rejectBusiness(SHELL_NOT_REGISTERED)
            ReadTerminalResult.NotRetained -> rejectBusiness(OUTPUT_NOT_RETAINED)
            is ReadTerminalResult.OffsetOutOfRange -> rejectBusiness(OFFSET_OUT_OF_RANGE)
            is ReadTerminalResult.Chunk -> res.slice
        }

    suspend fun follow(
        ref: EnvironmentTerminalRef,
        offset: ULong,
    ): kotlinx.coroutines.flow.Flow<io.github.stream29.kodex.rpc.models.EnvironmentTerminalFollowChunk> {
        read(ref, offset, 0u)
        return terminalStore.followOutput(ref, offset)
    }

    suspend fun write(
        host: AgentCliHostKey?,
        ref: EnvironmentTerminalRef,
        body: EnvironmentTerminalWriteRequest,
    ): EnvironmentTerminalOutputResult {
        val summary = details(ref)
        if (summary.status != EnvironmentTerminalStatus.Running) {
            rejectBusiness(
                SHELL_STDIN_CLOSED,
                "Terminal ${ref.value} is not running (${summary.status.name.lowercase()}).",
            )
        }
        val envId = EnvironmentId(summary.environmentId)
        val gateway = RemoteEnvironmentExecutionGateway(hub, envId, summary.agentId ?: host?.agentId, host?.invocationId)
        val result = gateway.writeTerminal(
            EnvironmentOperation.WriteTerminal(
                terminalId = ref,
                chars = body.chars,
                closeInput = body.closeInput,
            ),
        )
        if (result is RemoteExecutionResult.Failure) {
            throw mapShellFailure(result.state, defaultError = SHELL_STDIN_CLOSED)
        }
        if (body.closeInput) {
            terminalStore.markStdinClosed(ref)
        }
        val latest = terminalStore.get(ref) ?: summary
        return EnvironmentTerminalOutputResult(
            ref = latest.ref,
            environmentId = latest.environmentId,
            environmentName = latest.environmentName,
            status = latest.status,
            exitCode = latest.exitCode,
            output = "",
            nextOffset = latest.totalByteCount,
            totalByteCount = latest.totalByteCount,
            originalTokenCount = null,
            truncated = false,
            shell = latest.shell,
        )
    }

    suspend fun kill(host: AgentCliHostKey?, ref: EnvironmentTerminalRef) {
        val summary = details(ref)
        if (summary.status != EnvironmentTerminalStatus.Running) return
        // Authoritatively write `killed` tombstone first (and revoke terminal CLI credentials).
        // Even if the WS is currently offline, the next HTTP report receives 410 Gone and kills the process tree.
        terminalStore.markKilled(ref)
        val envId = EnvironmentId(summary.environmentId)
        if (hub.activeGeneration(envId) != null) {
            val gateway = RemoteEnvironmentExecutionGateway(hub, envId, summary.agentId ?: host?.agentId, host?.invocationId)
            val result = runCatching {
                withTimeoutOrNull(BestEffortKillTimeout) {
                    gateway.killTerminal(EnvironmentOperation.KillTerminal(ref))
                }
            }.getOrNull()
            if (result is RemoteExecutionResult.Failure) {
                terminalRoutesLogger.debug {
                    "Best-effort KillTerminal RPC for ${ref.value} did not complete (410 Gone fence remains active): " +
                        result.agentFacingMessage.singleLineDiagnostic()
                }
            }
        }
    }
}

private suspend fun buildTerminalOutputResult(
    store: EnvironmentTerminalStore,
    ref: EnvironmentTerminalRef,
    fallback: EnvironmentTerminalSummary,
    maxOutputTokens: UInt?,
): EnvironmentTerminalOutputResult {
    var summary = store.get(ref) ?: fallback
    var slice = (store.readOutput(ref, 0uL, UInt.MAX_VALUE) as? ReadTerminalResult.Chunk)?.slice
    if (summary.status == EnvironmentTerminalStatus.Running) {
        val recheck = store.get(ref)
        if (recheck != null) {
            summary = recheck
            if (recheck.status != EnvironmentTerminalStatus.Running) {
                slice = (store.readOutput(ref, 0uL, UInt.MAX_VALUE) as? ReadTerminalResult.Chunk)?.slice
            }
        }
    }
    val rawText = slice?.renderedBytes()?.decodeToString().orEmpty()
    val tokenBudget = maxOutputTokens?.toLong() ?: SpawnTerminalDefaultMaxOutputTokens
    val formatted = rawText.truncateSpawnTerminalOutputToTokenBudget(tokenBudget)
    val totalBytes = slice?.totalByteCount ?: summary.totalByteCount
    val approxTokens = maxOf(formatted.originalTokenCount, ((totalBytes + 3uL) / 4uL).toLong())
        .coerceAtMost(UInt.MAX_VALUE.toLong())
        .toUInt()
    val truncated = (slice?.omittedByteCount ?: 0uL) > 0uL || formatted.text != rawText
    return EnvironmentTerminalOutputResult(
        ref = summary.ref,
        environmentId = summary.environmentId,
        environmentName = summary.environmentName,
        status = summary.status,
        exitCode = summary.exitCode,
        output = formatted.text,
        nextOffset = slice?.nextOffset ?: totalBytes,
        totalByteCount = totalBytes,
        originalTokenCount = approxTokens,
        truncated = truncated,
        shell = summary.shell,
    )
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
                // Transition to `killed` tombstone first; best-effort KillTerminal RPC follows.
                terminalStore.markKilled(summary.ref)
                val envId = EnvironmentId(summary.environmentId)
                if (hub.activeGeneration(envId) != null) {
                    val result = runCatching {
                        withTimeoutOrNull(BestEffortKillTimeout) {
                            RemoteEnvironmentExecutionGateway(hub, envId).killTerminal(
                                EnvironmentOperation.KillTerminal(summary.ref),
                            )
                        }
                    }.getOrNull()
                    if (result is RemoteExecutionResult.Failure) {
                        terminalRoutesLogger.debug {
                            "Best-effort lease KillTerminal for ${summary.ref.value} failed: " +
                                result.agentFacingMessage.singleLineDiagnostic()
                        }
                    }
                }
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Throwable) {
            terminalRoutesLogger.warn(failure) { "Environment terminal lease reaper failed" }
        }
    }
}
