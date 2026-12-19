@file:OptIn(kotlin.time.ExperimentalTime::class, kotlin.uuid.ExperimentalUuidApi::class)

package io.github.stream29.kodex.terminal

import io.github.oshai.kotlinlogging.KotlinLogging
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.backend.http.BusinessErrorCode.*
import io.github.stream29.kodex.backend.http.rejectBusiness
import io.github.stream29.kodex.env.protocol.EnvironmentId
import io.github.stream29.kodex.env.protocol.EnvironmentOperation
import io.github.stream29.kodex.env.protocol.RemoteCallState
import io.github.stream29.kodex.eventbus.contract.DynamicEventErrorCode
import io.github.stream29.kodex.eventbus.contract.DynamicEventException
import io.github.stream29.kodex.rpc.models.AgentCliHostKey
import io.github.stream29.kodex.rpc.models.EnvironmentTerminalDetails
import io.github.stream29.kodex.rpc.models.EnvironmentTerminalOutputFrame
import io.github.stream29.kodex.rpc.models.EnvironmentTerminalOutputResult
import io.github.stream29.kodex.rpc.models.EnvironmentTerminalRef
import io.github.stream29.kodex.rpc.models.EnvironmentTerminalSpawnRequest
import io.github.stream29.kodex.rpc.models.EnvironmentTerminalSummary
import io.github.stream29.kodex.rpc.models.EnvironmentTerminalWriteRequest
import io.github.stream29.kodex.rpc.models.TerminalLifecycle
import io.github.stream29.kodex.tool.spawnterminal.SpawnTerminalDefaultMaxOutputTokens
import io.github.stream29.kodex.tool.spawnterminal.truncateSpawnTerminalOutputToTokenBudget
import io.github.stream29.kodex.utils.shellclient.StdoutSlice
import io.github.stream29.kodex.utils.shellclient.renderedBytes
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong
import kotlin.uuid.Uuid
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.withContext

private val terminalLogger = KotlinLogging.logger {}

public class TerminalService(
    private val environments: TerminalEnvironmentPort,
    private val shells: TerminalShellPort,
    private val terminalStore: TerminalStore,
    private val events: TerminalEventPort? = null,
) {
    public suspend fun handleOutputPush(
        ref: EnvironmentTerminalRef, environmentId: EnvironmentId, offset: ULong, deltaBytes: ByteArray,
    ): TerminalHttpReportResult = terminalStore.acceptHttpReport(ref, environmentId, offset, deltaBytes, null)

    public suspend fun handleExitedPush(
        ref: EnvironmentTerminalRef, environmentId: EnvironmentId, offset: ULong, deltaBytes: ByteArray, exitCode: Int,
    ): TerminalHttpReportResult = terminalStore.acceptHttpReport(ref, environmentId, offset, deltaBytes, exitCode)

    public suspend fun isAlive(ref: EnvironmentTerminalRef): Boolean = terminalStore.get(ref)?.lifecycle == TerminalLifecycle.Running

    // Only used by the in-process backend. Production allocation is transactional.
    private val localAgentTerminalClocks = ConcurrentHashMap<AgentId, AtomicLong>()
    private val localCliTerminalClock = AtomicLong()

    public suspend fun spawn(host: AgentCliHostKey?, body: EnvironmentTerminalSpawnRequest): EnvironmentTerminalOutputResult {
        if (body.command.isBlank() || body.timeoutSeconds < 0L || (body.ttlSeconds != null && body.ttlSeconds!! <= 0L)) {
            rejectBusiness(INVALID_REQUEST)
        }
        if (body.timeoutSeconds > 0L && events == null) rejectBusiness(UNAVAILABLE, "Terminal wait requires an event ledger.")
        val environmentId = environments.resolve(body.environmentName, host)
        val launch = shells.lowerLaunch(environmentId, body.shell, body.command)
        val resolvedName = body.name?.takeIf { it.isNotBlank() } ?: body.command

        val ref: EnvironmentTerminalRef
        val initialSummary: EnvironmentTerminalSummary
        val dispatchTicket: String?
        if (events != null) {
            val ticket = Uuid.generateV7().toString()
            dispatchTicket = ticket
            val prepared = try {
                events.prepare(environmentId, host?.agentId, body.notifyOnExit, ticket)
            } catch (exhausted: DynamicEventException) {
                if (exhausted.code == DynamicEventErrorCode.GenerationExhausted) {
                    rejectBusiness(GENERATION_EXHAUSTED, exhausted.message, exhausted)
                }
                throw exhausted
            }
            ref = prepared.ref
            initialSummary = try {
                terminalStore.reserveTerminalTicket(
                    ref = ref,
                    dispatchTicket = ticket,
                    prepareDeadlineEpochMs = prepared.prepareDeadlineEpochMs,
                    environmentId = environmentId,
                    agentId = host?.agentId,
                    rootAgentId = prepared.rootAgentId,
                    notifyOnExit = body.notifyOnExit,
                    name = resolvedName,
                    command = body.command,
                    cwd = body.cwd,
                    shell = launch.displayShellName,
                    ttlSeconds = body.ttlSeconds,
                )
            } catch (cancelled: CancellationException) {
                withContext(NonCancellable) {
                    if (runCatching { terminalStore.freezePreparingTicket(ref, ticket) }.getOrDefault(false)) {
                        runCatching { events.retire(ref, ticket, "TERMINAL_PREPARE_CANCELLED") }
                    }
                }
                throw cancelled
            } catch (failure: Exception) {
                withContext(NonCancellable) {
                    if (runCatching { terminalStore.freezePreparingTicket(ref, ticket) }.getOrDefault(false)) {
                        runCatching { events.retire(ref, ticket, "TERMINAL_PREPARE_FAILED") }
                    }
                }
                throw failure
            }
            val claimed = try {
                terminalStore.claimDispatchTicket(ref, ticket, prepared.prepareDeadlineEpochMs)
            } catch (cancelled: CancellationException) {
                withContext(NonCancellable) {
                    if (runCatching { terminalStore.freezePreparingTicket(ref, ticket) }.getOrDefault(false)) {
                        runCatching { events.retire(ref, ticket, "TERMINAL_PREPARE_CANCELLED") }
                    }
                }
                throw cancelled
            }
            if (!claimed) {
                withContext(NonCancellable) {
                    if (runCatching { terminalStore.freezePreparingTicket(ref, ticket) }.getOrDefault(false)) {
                        runCatching { events.retire(ref, ticket, "TERMINAL_TICKET_FROZEN") }
                    }
                }
                rejectBusiness(UNAVAILABLE, "Terminal dispatch ticket for ${ref.value} was frozen before dispatch.")
            }
        } else {
            dispatchTicket = null
            val creator = host?.agentId
            ref = try {
                if (creator == null) {
                    EnvironmentTerminalRef.forCli(localCliTerminalClock.updateAndGet { Math.incrementExact(it) })
                } else {
                    val clock = localAgentTerminalClocks.computeIfAbsent(creator) { AtomicLong() }
                    EnvironmentTerminalRef.forAgent(creator.value, clock.updateAndGet { Math.incrementExact(it) })
                }
            } catch (exhausted: ArithmeticException) {
                rejectBusiness(GENERATION_EXHAUSTED, "Terminal sequence is exhausted.", exhausted)
            }
            initialSummary = terminalStore.createPendingRunning(
                ref = ref,
                environmentId = environmentId,
                agentId = host?.agentId,
                name = resolvedName,
                command = body.command,
                cwd = body.cwd,
                shell = launch.displayShellName,
                ttlSeconds = body.ttlSeconds,
                notifyOnExit = body.notifyOnExit,
            )
        }

        val failureState = environments.spawn(
            environmentId, host,
            EnvironmentOperation.SpawnTerminal(
                terminalId = ref,
                command = launch.command,
                workingDirectory = body.cwd,
                shellSpec = launch.directShell,
                env = launch.extraEnv,
                login = body.login,
                tty = body.tty,
            ),
        )
        if (failureState != null) {
            if (failureState !is RemoteCallState.FailedDisconnectedUnknownOutcome) {
                withContext(NonCancellable) {
                    terminalStore.rollbackSpawn(ref, environmentId, host?.agentId, dispatchTicket)
                    if (events != null && dispatchTicket != null) {
                        runCatching { events.retire(ref, dispatchTicket, "TERMINAL_SPAWN_FAILED") }
                    }
                }
            }
            throw environments.failure(failureState)
        }
        if (events != null && dispatchTicket != null) {
            withContext(NonCancellable) {
                runCatching { events.confirm(ref, dispatchTicket) }
                    .onFailure { failure ->
                        terminalLogger.warn(failure) {
                            "Failed to confirm terminal ${ref.value} started in the event ledger; exit bridge remains authoritative."
                        }
                    }
            }
        }
        val decision = if (body.timeoutSeconds > 0L) {
            checkNotNull(events).awaitExit(ref, body.timeoutSeconds)
        } else null
        return buildTerminalOutputResult(terminalStore, ref, initialSummary, body.maxOutputTokens, decision)
    }

    public suspend fun list(environmentName: String?, agentId: AgentId? = null): List<EnvironmentTerminalSummary> =
        terminalStore.list(
            environmentName?.let(environments::lookup),
            agentId,
        )

    public fun observeList(environmentName: String?, agentId: AgentId?): Flow<List<EnvironmentTerminalSummary>> =
        terminalStore.observeList(
            environmentName?.let(environments::lookup),
            agentId,
        )

    public suspend fun details(ref: EnvironmentTerminalRef): EnvironmentTerminalDetails =
        terminalStore.getDetails(ref) ?: rejectBusiness(SHELL_NOT_REGISTERED)

    public suspend fun read(ref: EnvironmentTerminalRef, offset: ULong, limit: UInt): StdoutSlice =
        terminalStore.readOutput(ref, offset, limit).requireChunk().slice

    public suspend fun follow(
        ref: EnvironmentTerminalRef,
        offset: ULong,
    ): Flow<EnvironmentTerminalOutputFrame> {
        read(ref, offset, 0u)
        return terminalStore.followOutput(ref, offset)
    }

    public suspend fun write(
        host: AgentCliHostKey?,
        ref: EnvironmentTerminalRef,
        body: EnvironmentTerminalWriteRequest,
    ): EnvironmentTerminalOutputResult {
        val record = terminalStore.getRecord(ref) ?: rejectBusiness(SHELL_NOT_REGISTERED)
        val summary = record.summary
        if (summary.lifecycle != TerminalLifecycle.Running) {
            rejectBusiness(
                SHELL_STDIN_CLOSED,
                "Terminal ${ref.value} is not running (${summary.lifecycle}).",
            )
        }
        val envId = EnvironmentId(summary.environmentId)
        environments.write(
            envId, summary.agentId ?: host?.agentId, host?.invocationId,
            EnvironmentOperation.WriteTerminal(
                terminalId = ref,
                chars = body.chars,
                closeInput = body.closeInput,
            ),
        )
        if (body.closeInput) {
            terminalStore.markStdinClosed(ref)
        }
        val latest = terminalStore.getRecord(ref) ?: record
        return EnvironmentTerminalOutputResult(
            ref = ref,
            environmentId = latest.summary.environmentId,
            environmentName = latest.summary.environmentName,
            lifecycle = latest.summary.lifecycle,
            output = "",
            nextOffset = latest.totalByteCount,
            totalByteCount = latest.totalByteCount,
            originalTokenCount = null,
            truncated = false,
            shell = latest.summary.shell,
        )
    }

    public suspend fun kill(host: AgentCliHostKey?, ref: EnvironmentTerminalRef): Unit {
        val summary = terminalStore.get(ref) ?: rejectBusiness(SHELL_NOT_REGISTERED)
        if (summary.lifecycle != TerminalLifecycle.Running) return
        // Once the tombstone commits, finish dispatch even if the initiating HTTP call disconnects.
        withContext(NonCancellable) {
            if (terminalStore.markKilled(ref)) {
                environments.kill(EnvironmentId(summary.environmentId), ref, summary.agentId ?: host?.agentId, host?.invocationId)
            }
        }
    }
}

private suspend fun buildTerminalOutputResult(
    store: TerminalStore,
    ref: EnvironmentTerminalRef,
    fallback: EnvironmentTerminalSummary,
    maxOutputTokens: UInt?,
    decision: TerminalLifecycle?,
): EnvironmentTerminalOutputResult {
    val snapshot = store.readOutput(ref, 0uL, UInt.MAX_VALUE) as? TerminalReadResult.Chunk
    val summary = snapshot?.record?.summary ?: fallback
    val slice = snapshot?.slice
    val rawText = slice?.renderedBytes()?.decodeToString().orEmpty()
    val tokenBudget = maxOutputTokens?.toLong() ?: SpawnTerminalDefaultMaxOutputTokens
    val formatted = rawText.truncateSpawnTerminalOutputToTokenBudget(tokenBudget)
    val totalBytes = slice?.totalByteCount ?: 0uL
    val approxTokens = maxOf(formatted.originalTokenCount, ((totalBytes + 3uL) / 4uL).toLong())
        .coerceAtMost(UInt.MAX_VALUE.toLong())
        .toUInt()
    val truncated = (slice?.omittedByteCount ?: 0uL) > 0uL || formatted.text != rawText
    return EnvironmentTerminalOutputResult(
        ref = summary.ref,
        environmentId = summary.environmentId,
        environmentName = store.environmentName(summary.environmentId),
        lifecycle = decision ?: summary.lifecycle,
        output = formatted.text,
        nextOffset = slice?.nextOffset ?: totalBytes,
        totalByteCount = totalBytes,
        originalTokenCount = approxTokens,
        truncated = truncated,
        shell = summary.shell,
    )
}
