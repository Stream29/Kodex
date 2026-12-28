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
import io.github.stream29.kodex.tool.spawnterminal.ScriptRunRef
import io.github.stream29.kodex.rpc.models.EnvironmentTerminalSpawnRequest
import io.github.stream29.kodex.rpc.models.EnvironmentTerminalSummary
import io.github.stream29.kodex.rpc.models.EnvironmentTerminalWriteRequest
import io.github.stream29.kodex.rpc.models.TerminalLifecycle
import io.github.stream29.kodex.tool.spawnterminal.SpawnTerminalDefaultMaxOutputTokens
import io.github.stream29.kodex.tool.spawnterminal.projectSpawnTerminalOutputToTokenBudget
import io.github.stream29.kodex.utils.shellclient.StdoutSlice
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong
import kotlin.uuid.Uuid
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.withContext

private val terminalLogger = KotlinLogging.logger {}

public class ScriptRunService(
    private val environments: TerminalEnvironmentPort,
    private val shells: TerminalShellPort,
    private val terminalStore: TerminalStore,
    private val events: TerminalEventPort? = null,
) {
    public companion object {
        public suspend fun freezeUnclaimed(
            store: TerminalStore, ref: ScriptRunRef, ticket: String,
        ): Unit = withContext(NonCancellable) {
            runCatching { store.freezePreparingTicket(ref, ticket) }
                .onFailure { terminalLogger.warn(it) { "Failed to freeze terminal ${ref.value}." } }
        }
    }

    public suspend fun handleMetadataReport(
        ref: ScriptRunRef,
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

    public suspend fun isAlive(ref: ScriptRunRef): Boolean = terminalStore.get(ref)?.lifecycle == TerminalLifecycle.Running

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
                    ScriptRunRef.forCli(localCliTerminalClock.updateAndGet { Math.incrementExact(it) })
                } else {
                    val clock = localAgentTerminalClocks.computeIfAbsent(creator) { AtomicLong() }
                    ScriptRunRef.forAgent(creator.value, clock.updateAndGet { Math.incrementExact(it) })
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

    public suspend fun details(ref: ScriptRunRef): EnvironmentTerminalDetails =
        terminalStore.getDetails(ref) ?: throw TerminalRejected.Local(SHELL_NOT_REGISTERED)

    public suspend fun read(ref: ScriptRunRef, offset: ULong, limit: UInt): StdoutSlice =
        terminalStore.readOutput(ref, offset, limit).requireChunk().slice

    public suspend fun follow(
        ref: ScriptRunRef,
        offset: ULong,
    ): Flow<EnvironmentTerminalOutputFrame> = terminalStore.openFollowOutput(ref, offset)

    public suspend fun write(
        host: AgentCliHostKey?,
        ref: ScriptRunRef,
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

    public suspend fun kill(host: AgentCliHostKey?, ref: ScriptRunRef): Unit {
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
    ref: ScriptRunRef,
    fallback: EnvironmentTerminalSummary,
    maxOutputTokens: UInt?,
    awaited: TerminalCommandLifecycle,
): EnvironmentTerminalOutputResult {
    var latestRecord: TerminalRecord? = null
    var confirmedTerminal: TerminalCommandLifecycle? = awaited.takeUnless {
        it == TerminalCommandLifecycle.Running || it == TerminalCommandLifecycle.Unknown
    }
    var storageClosed = false

    fun observeRecord(record: TerminalRecord) {
        latestRecord = record
        if (confirmedTerminal == null && record.summary.lifecycle != TerminalLifecycle.Running) {
            confirmedTerminal = record.summary.lifecycle.toCommandLifecycle()
        }
    }

    suspend fun tryGetRecord(): TerminalRecord? = try {
        store.getRecord(ref)
    } catch (_: TerminalRejected.Closed) {
        storageClosed = true
        null
    }

    fun unsampledResult(
        summary: EnvironmentTerminalSummary,
        lifecycle: TerminalCommandLifecycle,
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

    val preRecord = if (awaited == TerminalCommandLifecycle.Running) {
        tryGetRecord()?.also(::observeRecord)
    } else {
        null
    }
    val initialLifecycle = confirmedTerminal
        ?: if (preRecord != null && !storageClosed) TerminalCommandLifecycle.Running else TerminalCommandLifecycle.Unknown

    if (confirmedTerminal == TerminalCommandLifecycle.Disconnected) {
        val rec = latestRecord ?: tryGetRecord()
        return unsampledResult(
            rec?.summary ?: fallback,
            TerminalCommandLifecycle.Disconnected,
            rec?.totalByteCount ?: 0uL,
            TerminalOutputIssue.Lost,
        )
    }
    if (storageClosed) {
        return unsampledResult(
            latestRecord?.summary ?: fallback,
            TerminalCommandLifecycle.Unknown,
            latestRecord?.totalByteCount ?: 0uL,
            TerminalOutputIssue.Unavailable,
        )
    }

    suspend fun settleFailure(
        attachedRecord: TerminalRecord?,
        failureReason: TerminalOutputReadFailure?,
        issueOverride: TerminalOutputIssue? = null,
        overrideTotal: ULong? = null,
    ): EnvironmentTerminalOutputResult {
        attachedRecord?.let(::observeRecord)
        val missingOrClosed = failureReason == TerminalOutputReadFailure.NotFound ||
            failureReason == TerminalOutputReadFailure.Closed
        if (failureReason == TerminalOutputReadFailure.Closed) {
            storageClosed = true
        }
        var liveObserved = when {
            storageClosed || missingOrClosed -> false
            attachedRecord != null -> attachedRecord.summary.lifecycle == TerminalLifecycle.Running
            else -> preRecord?.summary?.lifecycle == TerminalLifecycle.Running
        }
        val shouldRecheck = !storageClosed &&
            !missingOrClosed &&
            attachedRecord == null &&
            (preRecord == null || preRecord.summary.lifecycle == TerminalLifecycle.Running)
        if (shouldRecheck) {
            val rechecked = tryGetRecord()
            if (rechecked != null) {
                observeRecord(rechecked)
                liveObserved = rechecked.summary.lifecycle == TerminalLifecycle.Running
            } else {
                liveObserved = false
            }
        }
        val lifecycle = confirmedTerminal
            ?: if (liveObserved && !storageClosed) TerminalCommandLifecycle.Running else TerminalCommandLifecycle.Unknown
        val issue = issueOverride ?: when (failureReason) {
            TerminalOutputReadFailure.NotFound ->
                if (confirmedTerminal != null) TerminalOutputIssue.Lost else TerminalOutputIssue.Unavailable
            TerminalOutputReadFailure.NotRetained -> TerminalOutputIssue.Lost
            TerminalOutputReadFailure.Closed,
            TerminalOutputReadFailure.Busy,
            TerminalOutputReadFailure.Unavailable,
            TerminalOutputReadFailure.InvalidCursor,
            null,
            -> TerminalOutputIssue.Unavailable
        }
        return unsampledResult(
            latestRecord?.summary ?: fallback,
            lifecycle,
            overrideTotal ?: latestRecord?.totalByteCount ?: 0uL,
            issue,
        )
    }

    val read = try {
        store.readOutputSnapshot(ref)
    } catch (rejected: TerminalRejected) {
        if (rejected is TerminalRejected.Local && rejected.reason == SHELL_NOT_REGISTERED) {
            throw rejected
        }
        return when (rejected) {
            is TerminalRejected.Local -> when (rejected.reason) {
                OUTPUT_INCOMPLETE -> settleFailure(null, null, issueOverride = TerminalOutputIssue.Incomplete)
                OUTPUT_NOT_RETAINED -> settleFailure(null, null, issueOverride = TerminalOutputIssue.Lost)
                else -> settleFailure(null, TerminalOutputReadFailure.Unavailable)
            }
            is TerminalRejected.Remote -> settleFailure(null, TerminalOutputReadFailure.Unavailable)
            is TerminalRejected.Closed -> settleFailure(null, TerminalOutputReadFailure.Closed)
        }
    }
    return when (read) {
        is TerminalOutputReadFailed -> settleFailure(read.record, read.reason)
        TerminalReadResult.NotRetained -> settleFailure(null, TerminalOutputReadFailure.NotRetained)
        TerminalReadResult.NotFound -> settleFailure(null, TerminalOutputReadFailure.NotFound)
        is TerminalReadResult.OffsetOutOfRange -> settleFailure(
            attachedRecord = null,
            failureReason = null,
            issueOverride = TerminalOutputIssue.Unavailable,
            overrideTotal = read.totalByteCount,
        )
        is TerminalReadResult.Chunk -> {
            val summary = read.record.summary
            val slice = read.slice
            val lifecycle = if (confirmedTerminal == null && summary.lifecycle != TerminalLifecycle.Running) {
                summary.lifecycle.toCommandLifecycle()
            } else {
                initialLifecycle
            }
            val issue = when {
                read.incomplete -> TerminalOutputIssue.Incomplete
                confirmedTerminal != null && summary.lifecycle == TerminalLifecycle.Running -> TerminalOutputIssue.Incomplete
                else -> null
            }
            val tokenBudget = maxOutputTokens?.toLong() ?: SpawnTerminalDefaultMaxOutputTokens
            val projection = slice.projectSpawnTerminalOutputToTokenBudget(tokenBudget)
            val approxTokens = projection.originalTokenCount
                .coerceAtMost(UInt.MAX_VALUE.toLong())
                .toUInt()
            EnvironmentTerminalOutputResult(
                ref = summary.ref,
                environmentId = summary.environmentId,
                environmentName = store.environmentName(summary.environmentId),
                lifecycle = lifecycle,
                output = projection.text,
                nextOffset = slice.nextOffset,
                totalByteCount = slice.totalByteCount,
                originalTokenCount = approxTokens,
                truncated = projection.truncated,
                shell = summary.shell,
                outputIssue = issue,
            )
        }
    }
}
