@file:OptIn(kotlin.time.ExperimentalTime::class, kotlin.uuid.ExperimentalUuidApi::class)

package io.github.stream29.kodex.app.cloudbackend

import io.github.oshai.kotlinlogging.KotlinLogging
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.EventOutcome
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableTerminalExitedEvent
import io.github.stream29.kodex.agentstorage.cleanmodels.DynamicEventId
import io.github.stream29.kodex.agentstorage.cleanmodels.encode
import io.github.stream29.kodex.agentstorage.postgres.PostgresDatabase
import io.github.stream29.kodex.agentstorage.postgres.RowLockMode
import io.github.stream29.kodex.agentstorage.postgres.eventrouter.DynamicEventErrorCode
import io.github.stream29.kodex.agentstorage.postgres.eventrouter.DynamicEventException
import io.github.stream29.kodex.agentstorage.postgres.eventrouter.TerminalPreparingPayload
import io.github.stream29.kodex.agentstorage.postgres.eventrouter.ExpireAwaitJob
import io.github.stream29.kodex.agentstorage.postgres.eventrouter.WaitResolutionResult
import io.github.stream29.kodex.agentstorage.postgres.eventrouter.allocateAwaitId
import io.github.stream29.kodex.agentstorage.postgres.eventrouter.ensurePendingDynamicEventInTx
import io.github.stream29.kodex.agentstorage.postgres.eventrouter.lockDynamicEventsAscending
import io.github.stream29.kodex.agentstorage.postgres.eventrouter.lockEventAwaitsAscending
import io.github.stream29.kodex.agentstorage.postgres.eventrouter.resolveWaitInTx
import io.github.stream29.kodex.scheduler.contract.Guard
import io.github.stream29.kodex.scheduler.contract.ScheduleSpec
import io.github.stream29.kodex.scheduler.contract.normalizeJobInstant
import io.github.stream29.kodex.scheduler.postgres.withJobs
import io.github.stream29.kodex.agentstorage.postgres.eventrouter.allocateTerminalRef
import io.github.stream29.kodex.agentstorage.postgres.eventrouter.insertTerminalPreparingEventInTx
import io.github.stream29.kodex.agentstorage.postgres.eventrouter.registerOwnerInterestInTx
import io.github.stream29.kodex.agentstorage.postgres.lockSingleAgentInTree
import io.github.stream29.kodex.agentstorage.postgres.pgClockTimestamp
import io.github.stream29.kodex.agentstorage.postgres.suspendTransactionRetryingDrift
import io.github.stream29.kodex.backend.http.BusinessErrorCode
import io.github.stream29.kodex.backend.http.BusinessErrorCode.*
import io.github.stream29.kodex.env.protocol.EnvironmentDescriptor
import io.github.stream29.kodex.env.protocol.EnvironmentId
import io.github.stream29.kodex.env.protocol.EnvironmentOperation
import io.github.stream29.kodex.env.protocol.EnvironmentStatus
import io.github.stream29.kodex.env.protocol.RemoteCallState
import io.github.stream29.kodex.env.protocol.normalizeOptionalEnvironmentDisplayName
import io.github.stream29.kodex.env.workspace.CwdEnvironmentMatch
import io.github.stream29.kodex.env.workspace.matchEnvironment
import io.github.stream29.kodex.rpc.contract.http.GlobalBusinessRoutes as G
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
import io.github.stream29.kodex.utils.shellclient.renderedBytes
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineName
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.time.Clock
import kotlin.time.toJavaInstant
import java.sql.Connection
import java.time.ZoneOffset
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong
import kotlin.time.Duration.Companion.seconds
import kotlin.uuid.Uuid

private val terminalRoutesLogger = KotlinLogging.logger {}
private val BestEffortKillTimeout = 3.seconds
private val TerminalPrepareWindow = 60.seconds

private data class PreparedTerminalSpawn(
    val ref: EnvironmentTerminalRef,
    val rootAgentId: AgentId?,
    val prepareDeadlineEpochMs: Long,
)

internal fun CloudBusinessRoutes.registerEnvironmentTerminalDomains(
    terminals: CloudTerminalOperations,
) {
    stream(G.listEnvironmentTerminalsFlow) { _, body -> terminals.observeList(body.environmentName, body.agentId) }
    stream(G.followEnvironmentTerminalOutput) { p, _ -> terminals.follow(p.ref, p.offset) }
    unary(G.killEnvironmentTerminal) { p, _ -> daemon { terminals.kill(identity.host, p.ref) } }
}

internal class CloudTerminalOperations(
    private val hub: EnvironmentConnectionHub,
    private val terminalStore: EnvironmentTerminalStore,
    private val database: PostgresDatabase? = null,
    private val dynamicEventWakeups: Flow<Unit>? = null,
) {
    // Only used by the in-process/no-PG backend. Production allocation is transactional.
    private val localAgentTerminalClocks = ConcurrentHashMap<AgentId, AtomicLong>()
    private val localCliTerminalClock = AtomicLong()

    suspend fun spawn(host: AgentCliHostKey?, body: EnvironmentTerminalSpawnRequest): EnvironmentTerminalOutputResult {
        if (body.command.isBlank() || body.timeoutSeconds < 0L || (body.ttlSeconds != null && body.ttlSeconds!! <= 0L)) {
            rejectBusiness(INVALID_REQUEST)
        }
        if (body.timeoutSeconds > 0L && database == null) rejectBusiness(UNAVAILABLE, "Terminal wait requires PostgreSQL.")
        val descriptor = hub.listEnvironments().resolveEnvironmentDescriptor(body.environmentName, host, requireOnline = true)
        val launch = hub.resolveShellLaunch(descriptor.environmentId, body.shell, body.command)
        val resolvedName = body.name?.takeIf { it.isNotBlank() } ?: body.command

        val ref: EnvironmentTerminalRef
        val initialSummary: EnvironmentTerminalSummary
        val dispatchTicket: String?
        if (database != null) {
            val ticket = Uuid.generateV7().toString()
            dispatchTicket = ticket
            val prepared = try {
                database.suspendTransactionRetryingDrift {
                    val lockedOwner = host?.agentId?.let { lockSingleAgentInTree(it, RowLockMode.NoKeyUpdate) }
                    val pgOwner = lockedOwner?.agentId?.takeIf { body.notifyOnExit }
                    val pgRoot = lockedOwner?.rootAgentId
                    val allocatedRef = allocateTerminalRef(database.config.schema, creator = lockedOwner?.agentId)
                    val prepareDeadline = pgClockTimestamp() + TerminalPrepareWindow
                    insertTerminalPreparingEventInTx(
                        ref = allocatedRef,
                        payload = TerminalPreparingPayload(
                            dispatchTicket = ticket,
                            environmentId = descriptor.environmentId.value,
                            ownerAgentId = pgOwner,
                            rootAgentId = pgRoot,
                            notifyOnExit = body.notifyOnExit,
                        ),
                        deadline = prepareDeadline,
                    )
                    if (pgOwner != null) {
                        registerOwnerInterestInTx(DynamicEventId.Exited(allocatedRef).encode(), pgOwner, ownerEpoch = null)
                    }
                    PreparedTerminalSpawn(allocatedRef, pgRoot, prepareDeadline.toEpochMilliseconds())
                }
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
                    environmentId = descriptor.environmentId,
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
                        runCatching { retireTerminalPreparingInPg(database, ref, ticket, "TERMINAL_PREPARE_CANCELLED") }
                    }
                }
                throw cancelled
            } catch (failure: Exception) {
                withContext(NonCancellable) {
                    if (runCatching { terminalStore.freezePreparingTicket(ref, ticket) }.getOrDefault(false)) {
                        runCatching { retireTerminalPreparingInPg(database, ref, ticket, "TERMINAL_PREPARE_FAILED") }
                    }
                }
                throw failure
            }
            val claimed = try {
                terminalStore.claimDispatchTicket(ref, ticket, prepared.prepareDeadlineEpochMs)
            } catch (cancelled: CancellationException) {
                withContext(NonCancellable) {
                    if (runCatching { terminalStore.freezePreparingTicket(ref, ticket) }.getOrDefault(false)) {
                        runCatching { retireTerminalPreparingInPg(database, ref, ticket, "TERMINAL_PREPARE_CANCELLED") }
                    }
                }
                throw cancelled
            }
            if (!claimed) {
                withContext(NonCancellable) {
                    if (runCatching { terminalStore.freezePreparingTicket(ref, ticket) }.getOrDefault(false)) {
                        runCatching { retireTerminalPreparingInPg(database, ref, ticket, "TERMINAL_TICKET_FROZEN") }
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
                environmentId = descriptor.environmentId,
                agentId = host?.agentId,
                name = resolvedName,
                command = body.command,
                cwd = body.cwd,
                shell = launch.displayShellName,
                ttlSeconds = body.ttlSeconds,
                notifyOnExit = body.notifyOnExit,
            )
        }

        val gateway = RemoteEnvironmentExecutionGateway(hub, descriptor.environmentId, host?.agentId, host?.invocationId)
        val result = gateway.spawnTerminal(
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
        if (result is RemoteExecutionResult.Failure) {
            if (result.state !is RemoteCallState.FailedDisconnectedUnknownOutcome) {
                withContext(NonCancellable) {
                    terminalStore.rollbackSpawn(ref, descriptor.environmentId, host?.agentId, dispatchTicket)
                    if (database != null && dispatchTicket != null) {
                        runCatching { retireTerminalPreparingInPg(database, ref, dispatchTicket, "TERMINAL_SPAWN_FAILED") }
                    }
                }
            }
            throw mapShellFailure(result.state)
        }
        if (database != null && dispatchTicket != null) {
            withContext(NonCancellable) {
                runCatching { confirmTerminalStartedInPg(database, ref, dispatchTicket) }
                    .onFailure { failure ->
                        terminalRoutesLogger.warn(failure) {
                            "Failed to confirm terminal ${ref.value} started in PostgreSQL; exit bridge remains authoritative."
                        }
                    }
            }
        }
        val decision = if (body.timeoutSeconds > 0L) {
            checkNotNull(database).awaitTerminalExit(ref, body.timeoutSeconds, dynamicEventWakeups)
        } else null
        return buildTerminalOutputResult(terminalStore, ref, initialSummary, body.maxOutputTokens, decision)
    }

    suspend fun list(environmentName: String?, agentId: AgentId? = null) =
        terminalStore.list(
            environmentName?.let { hub.environments.value.resolveEnvironmentDescriptor(it, null, requireOnline = false).environmentId },
            agentId,
        )

    fun observeList(environmentName: String?, agentId: AgentId?) =
        terminalStore.observeList(
            environmentName?.let { hub.environments.value.resolveEnvironmentDescriptor(it, null, requireOnline = false).environmentId },
            agentId,
        )

    suspend fun details(ref: EnvironmentTerminalRef): EnvironmentTerminalDetails =
        terminalStore.getDetails(ref) ?: rejectBusiness(SHELL_NOT_REGISTERED)

    suspend fun read(ref: EnvironmentTerminalRef, offset: ULong, limit: UInt) =
        terminalStore.readOutput(ref, offset, limit).requireChunk().slice

    suspend fun follow(
        ref: EnvironmentTerminalRef,
        offset: ULong,
    ): Flow<EnvironmentTerminalOutputFrame> {
        read(ref, offset, 0u)
        return terminalStore.followOutput(ref, offset)
    }

    suspend fun write(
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

    suspend fun kill(host: AgentCliHostKey?, ref: EnvironmentTerminalRef) {
        val summary = terminalStore.get(ref) ?: rejectBusiness(SHELL_NOT_REGISTERED)
        if (summary.lifecycle != TerminalLifecycle.Running) return
        // Once the tombstone commits, finish dispatch even if the initiating HTTP call disconnects.
        withContext(NonCancellable) {
            if (terminalStore.markKilled(ref)) {
                hub.dispatchTerminalKill(EnvironmentId(summary.environmentId), ref, summary.agentId ?: host?.agentId, host?.invocationId)
            }
        }
    }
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
            RemoteEnvironmentExecutionGateway(this@dispatchTerminalKill, environmentId, agentId, invocationId)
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

/** The request owns this external W. If it disconnects, await.expire still closes W and releases its interests. */
internal suspend fun PostgresDatabase.awaitTerminalExit(
    ref: EnvironmentTerminalRef,
    timeoutSeconds: Long,
    wakeups: Flow<Unit>? = null,
): TerminalLifecycle {
    require(timeoutSeconds > 0)
    val schema = config.schema
    val exitId = DynamicEventId.Exited(ref).encode()
    val awaitId = suspendTransactionRetryingDrift {
        val id = allocateAwaitId(schema)
        val pgNow = pgClockTimestamp()
        val deadline = normalizeJobInstant(pgNow + timeoutSeconds.seconds)
        val attachedUntil = normalizeJobInstant(deadline + 300.seconds)
        val timeoutId = DynamicEventId.Timeout(id).encode()
        val jdbc = connection.connection as Connection
        jdbc.prepareStatement(
            """
            INSERT INTO event_awaits (
                await_id, mode, principal, expires_at,
                attach_seq, attach_claimed, attach_handle, active_until, attached_until
            ) VALUES (?, 'external', ?, ?, 1, TRUE, ?, ?, ?)
            """.trimIndent(),
        ).use { stmt ->
            stmt.setLong(1, id.value)
            stmt.setString(2, "terminal-spawn:${ref.value}")
            stmt.setObject(3, deadline.toJavaInstant().atOffset(ZoneOffset.UTC))
            stmt.setString(4, "terminal-spawn:${ref.value}:${id.value}")
            stmt.setObject(5, deadline.toJavaInstant().atOffset(ZoneOffset.UTC))
            stmt.setObject(6, attachedUntil.toJavaInstant().atOffset(ZoneOffset.UTC))
            stmt.executeUpdate()
        }
        if (exitId !in lockDynamicEventsAscending(listOf(exitId))) {
            rejectBusiness(UNAVAILABLE, "Terminal ${ref.value} has no exit ledger entry.")
        }
        ensurePendingDynamicEventInTx(timeoutId)
        jdbc.prepareStatement(
            "INSERT INTO event_interests (event_id, await_id, position) VALUES (?, ?, 0), (?, ?, 1)",
        ).use { stmt ->
            stmt.setString(1, timeoutId)
            stmt.setLong(2, id.value)
            stmt.setString(3, exitId)
            stmt.setLong(4, id.value)
            stmt.executeUpdate()
        }
        withJobs { upsert(ExpireAwaitJob, id.value, ScheduleSpec.OneShot(deadline), Guard.Missing) }
        id
    }
    val targets = listOf(exitId, DynamicEventId.Timeout(awaitId).encode())
    try {
        while (true) {
            val outcome = suspendTransactionRetryingDrift {
                val wait = lockEventAwaitsAscending(listOf(awaitId))[awaitId]
                    ?: rejectBusiness(UNAVAILABLE, "Terminal wait ${awaitId.value} expired.")
                wait.decodedOutcomeOrNull() ?: when (
                    val result = resolveWaitInTx(schema, wait, lockDynamicEventsAscending(targets), pgClockTimestamp())
                ) {
                    is WaitResolutionResult.Resolved -> result.outcome
                    is WaitResolutionResult.AlreadyResolved -> result.outcome
                    WaitResolutionResult.StillPending -> null
                }
            }
            when (outcome) {
                is EventOutcome.Occurred -> {
                    check(outcome.eventId == exitId)
                    val exit = terminalExitBody(ref, outcome.payloadJson)
                    return when (exit.status) {
                        StableTerminalExitedEvent.Status.Exited -> TerminalLifecycle.Exited(checkNotNull(exit.exitCode))
                        StableTerminalExitedEvent.Status.Killed -> TerminalLifecycle.Killed
                        StableTerminalExitedEvent.Status.Disconnected ->
                            rejectBusiness(UNAVAILABLE, "Terminal ${ref.value} disconnected; exit status is unknown.")
                    }
                }
                is EventOutcome.TimedOut -> return TerminalLifecycle.Running
                is EventOutcome.Retired -> rejectBusiness(UNAVAILABLE, outcome.reason)
                is EventOutcome.DeliveryFailed -> rejectBusiness(UNAVAILABLE, outcome.reason)
                null -> {
                    // This timer only repairs missed notifications. PostgreSQL alone decides timeout vs exit.
                    if (wakeups == null) delay(1.seconds) else withTimeoutOrNull(1.seconds) { wakeups.first() }
                }
            }
        }
    } finally {
        withContext(NonCancellable) {
            runCatching {
                suspendTransactionRetryingDrift {
                    val jdbc = connection.connection as Connection
                    jdbc.prepareStatement(
                        """
                        UPDATE event_awaits
                        SET attach_claimed = FALSE, attach_handle = NULL, active_until = NULL
                        WHERE await_id = ?
                        """.trimIndent(),
                    ).use { stmt ->
                        stmt.setLong(1, awaitId.value)
                        stmt.executeUpdate()
                    }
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
    decision: TerminalLifecycle?,
): EnvironmentTerminalOutputResult {
    val snapshot = store.readOutput(ref, 0uL, UInt.MAX_VALUE) as? ReadTerminalResult.Chunk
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
    terminalStore: EnvironmentTerminalStore,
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
                        terminalStore.drainTerminalExitOutbox(database)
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
                terminalStore.reapExpiredTerminals(database) { env, ref -> hub.dispatchTerminalKill(env, ref) }
                terminalStore.scanExpiredPreparingTickets(database)
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Throwable) {
            terminalRoutesLogger.warn(failure) { "Environment terminal lease reaper failed" }
        }
    }
}
