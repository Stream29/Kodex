@file:OptIn(kotlin.time.ExperimentalTime::class, kotlin.uuid.ExperimentalUuidApi::class)

package io.github.stream29.kodex.terminal

import io.github.stream29.kodex.terminal.TerminalReason.*
import io.github.oshai.kotlinlogging.KotlinLogging
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.env.protocol.EnvironmentId
import io.github.stream29.kodex.env.protocol.EnvironmentOperation
import io.github.stream29.kodex.rpc.models.AgentCliHostKey
import io.github.stream29.kodex.rpc.models.EnvironmentTerminalDetails
import io.github.stream29.kodex.rpc.models.EnvironmentTerminalOutputFrame
import io.github.stream29.kodex.rpc.models.EnvironmentTerminalOutputResult
import io.github.stream29.kodex.rpc.models.TerminalCommandLifecycle
import io.github.stream29.kodex.rpc.models.TerminalOutputIssue
import io.github.stream29.kodex.rpc.models.toCommandLifecycle
import io.github.stream29.kodex.tool.spawnterminal.EnvironmentTerminalRef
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
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.withContext

private val terminalLogger = KotlinLogging.logger {}

public class TerminalService(
    private val environments: TerminalEnvironmentPort,
    private val shells: TerminalShellPort,
    private val terminalStore: TerminalStore,
    private val events: TerminalEventPort? = null,
) {
    public companion object {
        public suspend fun freezeUnclaimed(
            store: TerminalStore, ref: EnvironmentTerminalRef, ticket: String,
        ): Unit = withContext(NonCancellable) {
            runCatching { store.freezePreparingTicket(ref, ticket) }
                .onFailure { terminalLogger.warn(it) { "Failed to freeze terminal ${ref.value}." } }
        }
    }

    public suspend fun handleMetadataReport(
        ref: EnvironmentTerminalRef,
        environmentId: EnvironmentId,
        dispatchTicket: String,
        totalByteCount: ULong,
        exitCode: Int?,
    ): TerminalHttpReportResult = terminalStore.acceptMetadataReport(
        callerEnvironmentId = environmentId,
        ref = ref,
        dispatchTicket = dispatchTicket,
        totalByteCount = totalByteCount,
        exitCode = exitCode,
    )

    public suspend fun isAlive(ref: EnvironmentTerminalRef): Boolean = terminalStore.get(ref)?.lifecycle == TerminalLifecycle.Running

    // Only used by the in-process backend. Production allocation is transactional.
    private val localAgentTerminalClocks = ConcurrentHashMap<AgentId, AtomicLong>()
    private val localCliTerminalClock = AtomicLong()

    public suspend fun spawn(host: AgentCliHostKey?, body: EnvironmentTerminalSpawnRequest): EnvironmentTerminalOutputResult {
        if (body.command.isBlank() || body.timeoutSeconds < 0L || (body.ttlSeconds != null && body.ttlSeconds!! <= 0L)) {
            throw TerminalRejected.Local(INVALID_REQUEST)
        }
        if (body.timeoutSeconds > 0L && events == null) throw TerminalRejected.Local(UNAVAILABLE, "Terminal wait requires an event ledger.")
        val environmentId = environments.resolve(body.environmentName, host)
        val launch = shells.lowerLaunch(environmentId, body.shell, body.command)
        val resolvedName = body.name?.takeIf { it.isNotBlank() } ?: body.command

        val dispatchTicket = Uuid.generateV7().toString()
        val allocated = events?.allocateRef(host)
        val ref = allocated?.ref ?: run {
            val creator = host?.agentId
            try {
                if (creator == null) {
                    EnvironmentTerminalRef.forCli(localCliTerminalClock.updateAndGet { Math.incrementExact(it) })
                } else {
                    val clock = localAgentTerminalClocks.computeIfAbsent(creator) { AtomicLong() }
                    EnvironmentTerminalRef.forAgent(creator.value, clock.updateAndGet { Math.incrementExact(it) })
                }
            } catch (exhausted: ArithmeticException) {
                throw TerminalRejected.Local(GENERATION_EXHAUSTED, "Terminal sequence is exhausted.", exhausted)
            }
        }
        val initialSummary = terminalStore.claimDispatchTicket(
            ref = ref,
            dispatchTicket = dispatchTicket,
            environmentId = environmentId,
            agentId = host?.agentId,
            rootAgentId = allocated?.rootAgentId,
            notifyOnExit = body.notifyOnExit,
            name = resolvedName,
            command = body.command,
            cwd = body.cwd,
            shell = launch.displayShellName,
            ttlSeconds = body.ttlSeconds,
        ) ?: throw TerminalRejected.Local(UNAVAILABLE, "Terminal dispatch ticket for ${ref.value} was frozen before dispatch.")

        val failureState = environments.spawn(
            environmentId, host,
            EnvironmentOperation.SpawnTerminal(
                terminalId = ref,
                dispatchTicket = dispatchTicket,
                command = launch.command,
                workingDirectory = body.cwd,
                shellSpec = launch.directShell,
                env = launch.extraEnv,
                login = body.login,
                tty = body.tty,
            ),
        )
        if (failureState != null) {
            if (!failureState.sideEffectsPossible) {
                withContext(NonCancellable) {
                    terminalStore.rollbackSpawn(ref, environmentId, host?.agentId, dispatchTicket)
                }
            }
            throw TerminalRejected.Remote(TerminalOperation.Spawn, failureState)
        }
        if (body.timeoutSeconds == 0L) {
            return EnvironmentTerminalOutputResult(
                ref = initialSummary.ref,
                environmentId = initialSummary.environmentId,
                environmentName = terminalStore.environmentName(initialSummary.environmentId),
                lifecycle = initialSummary.lifecycle.toCommandLifecycle(),
                output = "",
                nextOffset = 0uL,
                totalByteCount = 0uL,
                originalTokenCount = null,
                truncated = false,
                shell = initialSummary.shell,
                outputIssue = TerminalOutputIssue.Unsampled,
                countsSampled = true,
            )
        }
        val awaited = checkNotNull(events).awaitExit(ref, body.timeoutSeconds)
        currentCoroutineContext()[TerminalCallerVerifier]?.verify?.invoke()
        val result = buildTerminalOutputResult(terminalStore, ref, initialSummary, body.maxOutputTokens, awaited)
        // The exit may outlive the registration. Fallback metadata is not an authorization.
        terminalStore.requireAccess(initialSummary)
        return result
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
        terminalStore.getDetails(ref) ?: throw TerminalRejected.Local(SHELL_NOT_REGISTERED)

    public suspend fun read(ref: EnvironmentTerminalRef, offset: ULong, limit: UInt): StdoutSlice =
        terminalStore.readOutput(ref, offset, limit).requireChunk().slice

    public suspend fun follow(
        ref: EnvironmentTerminalRef,
        offset: ULong,
    ): Flow<EnvironmentTerminalOutputFrame> = terminalStore.openFollowOutput(ref, offset)

    public suspend fun write(
        host: AgentCliHostKey?,
        ref: EnvironmentTerminalRef,
        body: EnvironmentTerminalWriteRequest,
    ): EnvironmentTerminalOutputResult {
        currentCoroutineContext()[TerminalCallerVerifier]?.verify?.invoke()
        val record = terminalStore.getRecord(ref) ?: throw TerminalRejected.Local(SHELL_NOT_REGISTERED)
        val summary = record.summary
        if (summary.lifecycle != TerminalLifecycle.Running) {
            throw TerminalRejected.Local(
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
        val latest = terminalStore.getRecord(ref) ?: run {
            terminalStore.requireAccess(summary)
            record
        }
        return EnvironmentTerminalOutputResult(
            ref = ref,
            environmentId = latest.summary.environmentId,
            environmentName = latest.summary.environmentName,
            lifecycle = latest.summary.lifecycle.toCommandLifecycle(),
            output = "",
            nextOffset = latest.totalByteCount,
            totalByteCount = latest.totalByteCount,
            originalTokenCount = null,
            truncated = false,
            shell = latest.summary.shell,
            countsSampled = true,
        )
    }

    public suspend fun kill(host: AgentCliHostKey?, ref: EnvironmentTerminalRef): Unit {
        currentCoroutineContext()[TerminalCallerVerifier]?.verify?.invoke()
        val summary = terminalStore.get(ref) ?: throw TerminalRejected.Local(SHELL_NOT_REGISTERED)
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
    awaited: TerminalCommandLifecycle,
): EnvironmentTerminalOutputResult {
    var latestRecord: TerminalRecord? = null
    var lifecycle: TerminalCommandLifecycle = awaited
    if (awaited == TerminalCommandLifecycle.Running) {
        latestRecord = store.getRecord(ref)
        lifecycle = when {
            latestRecord == null -> TerminalCommandLifecycle.Unknown
            latestRecord.summary.lifecycle != TerminalLifecycle.Running -> latestRecord.summary.lifecycle.toCommandLifecycle()
            else -> TerminalCommandLifecycle.Running
        }
    }
    val confirmedTerminal = lifecycle.takeUnless {
        it == TerminalCommandLifecycle.Running || it == TerminalCommandLifecycle.Unknown
    }
    fun unsampledResult(
        summary: EnvironmentTerminalSummary,
        totalBytes: ULong,
        issue: TerminalOutputIssue,
    ): EnvironmentTerminalOutputResult = EnvironmentTerminalOutputResult(
        ref = summary.ref,
        environmentId = summary.environmentId,
        environmentName = store.environmentName(summary.environmentId),
        lifecycle = lifecycle,
        output = "",
        nextOffset = 0uL,
        totalByteCount = totalBytes,
        originalTokenCount = null,
        truncated = false,
        shell = summary.shell,
        outputIssue = issue,
        countsSampled = true,
    )
    if (lifecycle == TerminalCommandLifecycle.Disconnected) {
        val rec = latestRecord ?: store.getRecord(ref)
        return unsampledResult(rec?.summary ?: fallback, rec?.totalByteCount ?: 0uL, TerminalOutputIssue.Lost)
    }
    val read = try {
        store.readOutput(ref, 0uL, UInt.MAX_VALUE)
    } catch (rejected: TerminalRejected) {
        val issue = when (rejected) {
            is TerminalRejected.Local -> when (rejected.reason) {
                OUTPUT_INCOMPLETE -> TerminalOutputIssue.Incomplete
                OUTPUT_NOT_RETAINED -> TerminalOutputIssue.Lost
                SHELL_NOT_REGISTERED -> {
                    if (confirmedTerminal == null) lifecycle = TerminalCommandLifecycle.Unknown
                    if (confirmedTerminal != null) TerminalOutputIssue.Lost else TerminalOutputIssue.Unavailable
                }
                else -> TerminalOutputIssue.Unavailable
            }
            is TerminalRejected.Remote,
            is TerminalRejected.Closed,
            -> TerminalOutputIssue.Unavailable
        }
        val rec = latestRecord ?: if (rejected is TerminalRejected.Local && rejected.reason == SHELL_NOT_REGISTERED) {
            null
        } else {
            store.getRecord(ref)
        }
        if (lifecycle == TerminalCommandLifecycle.Running && rec != null && rec.summary.lifecycle != TerminalLifecycle.Running) {
            lifecycle = rec.summary.lifecycle.toCommandLifecycle()
        }
        return unsampledResult(rec?.summary ?: fallback, rec?.totalByteCount ?: 0uL, issue)
    }
    return when (read) {
        TerminalReadResult.NotRetained -> {
            val rec = latestRecord ?: store.getRecord(ref)
            if (lifecycle == TerminalCommandLifecycle.Running && rec != null && rec.summary.lifecycle != TerminalLifecycle.Running) {
                lifecycle = rec.summary.lifecycle.toCommandLifecycle()
            }
            unsampledResult(rec?.summary ?: fallback, rec?.totalByteCount ?: 0uL, TerminalOutputIssue.Lost)
        }
        TerminalReadResult.NotFound -> {
            if (confirmedTerminal == null) lifecycle = TerminalCommandLifecycle.Unknown
            unsampledResult(
                latestRecord?.summary ?: fallback,
                latestRecord?.totalByteCount ?: 0uL,
                if (confirmedTerminal != null) TerminalOutputIssue.Lost else TerminalOutputIssue.Unavailable,
            )
        }
        is TerminalReadResult.OffsetOutOfRange -> {
            val rec = latestRecord ?: store.getRecord(ref)
            unsampledResult(rec?.summary ?: fallback, read.totalByteCount, TerminalOutputIssue.Unavailable)
        }
        is TerminalReadResult.Chunk -> {
            val summary = read.record.summary
            val slice = read.slice
            if (confirmedTerminal == null && summary.lifecycle != TerminalLifecycle.Running) {
                lifecycle = summary.lifecycle.toCommandLifecycle()
            }
            val issue = when {
                read.incomplete -> TerminalOutputIssue.Incomplete
                confirmedTerminal != null && summary.lifecycle == TerminalLifecycle.Running -> TerminalOutputIssue.Incomplete
                else -> null
            }
            val rawText = slice.renderedBytes().decodeToString()
            val tokenBudget = maxOutputTokens?.toLong() ?: SpawnTerminalDefaultMaxOutputTokens
            val formatted = rawText.truncateSpawnTerminalOutputToTokenBudget(tokenBudget)
            val totalBytes = slice.totalByteCount
            val approxTokens = maxOf(formatted.originalTokenCount, ((totalBytes + 3uL) / 4uL).toLong())
                .coerceAtMost(UInt.MAX_VALUE.toLong())
                .toUInt()
            val truncated = slice.omittedByteCount > 0uL || formatted.text != rawText
            EnvironmentTerminalOutputResult(
                ref = summary.ref,
                environmentId = summary.environmentId,
                environmentName = store.environmentName(summary.environmentId),
                lifecycle = lifecycle,
                output = formatted.text,
                nextOffset = slice.nextOffset,
                totalByteCount = totalBytes,
                originalTokenCount = approxTokens,
                truncated = truncated,
                shell = summary.shell,
                outputIssue = issue,
            )
        }
    }
}
