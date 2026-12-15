package io.github.stream29.kodex.app.cloudbackend.cli.streaming

import io.github.oshai.kotlinlogging.KotlinLogging
import io.github.stream29.kodex.agentruntime.contract.AcpBridgeRegistry
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.AwaitId
import io.github.stream29.kodex.agentstorage.cleanmodels.DynamicEventId
import io.github.stream29.kodex.agentstorage.cleanmodels.EventOutcome
import io.github.stream29.kodex.agentstorage.contract.RevertClockMismatchException
import io.github.stream29.kodex.agentstorage.postgres.eventrouter.*
import io.github.stream29.kodex.agentturn.contract.*
import io.github.stream29.kodex.app.cloudbackend.AgentCliHostKey
import io.github.stream29.kodex.app.cloudbackend.BusinessRejected
import io.github.stream29.kodex.app.cloudbackend.cli.core.*
import io.github.stream29.kodex.app.cloudbackend.rejectBusiness
import io.github.stream29.kodex.backend.http.BusinessErrorCode
import io.github.stream29.kodex.backend.http.CliResumeCursor
import io.github.stream29.kodex.backend.http.CliStreamFrame
import io.github.stream29.kodex.cli.contract.CliCommandId
import io.github.stream29.kodex.rpc.server.AgentAskDisabled
import io.github.stream29.kodex.rpc.server.AgentOperationRejected
import io.github.stream29.kodex.utils.rpcexception.AgentNotFound
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.*
import java.util.UUID
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource

private val logger = KotlinLogging.logger {}
internal val CliContext.waitPrincipal: String get() = host?.let {
    "agent:${it.agentId.value}" + (it.terminalId?.let { ref -> ":terminal:${ref.value}" } ?: "")
} ?: "operator"

// A projection tag, not an alternative identity. A raw --event ...:resolved uses the untagged principal.
internal val CliContext.askObserverPrincipal: String get() = "$waitPrincipal|ask_wait"

// Like agent status and ask get, reads span the authenticated Home (including retained facts).
// Only private wait timeouts are outside that read scope, even for the operator.
internal val homeEventReader = DynamicEventAuthorizer { id, _, _, _ -> id !is DynamicEventId.Timeout }

internal fun CliHandlers.registerCliEventAwaitCommand(waits: CliEventWaits) {
    command(CliCommandId.EventAwait) { args -> waitRequest { waits.open(this, args) } }
    resumeEvent = { cursor -> waitRequest { waits.resume(this, cursor) } }
}

internal suspend fun waitRequest(open: suspend () -> CliResult.Stream): CliResult.Stream = try {
    open()
} catch (failure: CliUsageException) {
    throw failure
} catch (failure: Exception) {
    currentCoroutineContext().ensureActive()
    failure.waitFailure().stream()
}

private fun Exception.waitFailure(): CliResult.Text = cliBusinessFailure(when (this) {
    is BusinessRejected -> code
    is DynamicEventException -> BusinessErrorCode.valueOf(code.wireCode)
    is AgentOperationRejected -> code
    is AgentNotFound -> BusinessErrorCode.AGENT_NOT_FOUND
    is AgentAskDisabled -> BusinessErrorCode.ASK_DISABLED
    is RevertClockMismatchException -> BusinessErrorCode.REVERT_CLOCK_MISMATCH
    else -> {
        logger.warn(this) { "Wait service unavailable" }
        BusinessErrorCode.UNAVAILABLE
    }
})

internal fun CliResult.Text.stream(): CliResult.Stream = CliResult.Stream(flow { sendResult(this@stream) })

private suspend fun FlowCollector<CliStreamFrame?>.sendResult(result: CliResult.Text) {
    if (result.body.isNotEmpty()) {
        emit(if (result.exitCode == 0) CliStreamFrame.Stdout(result.body) else CliStreamFrame.Stderr(result.body))
    }
    emit(CliStreamFrame.Exit(result.exitCode))
}

internal fun EventOutcome.cliOutput(ask: Boolean): CliResult.Text {
    if (ask) return askOutput()
    val encoded = CliJson.encodeToJsonElement(EventOutcome.serializer(), this).jsonObject
    if (this !is EventOutcome.Occurred) return cliJson(encoded)
    val payload = try {
        CliJson.parseToJsonElement(payloadJson)
    } catch (_: IllegalArgumentException) {
        JsonPrimitive(payloadJson)
    }
    return cliJson(JsonObject(encoded - "payload_json" + ("payload" to payload)))
}

private fun reconnect(id: AwaitId, version: Long, remaining: Long?) =
    CliStreamFrame.Reconnect(CliResumeCursor.EventAwait(id.value, version), remaining)

private fun EventAwaitRecord.matches(scope: AcpPromptScope): Boolean =
    leaseId == scope.leaseId.value && epoch == scope.epoch && turnClock == scope.turnClock && promptSeq == scope.promptSeq

internal class CliEventWaits(
    val store: EventAwaitAttachmentStore,
    private val turns: TurnStore,
    val draining: Deferred<Unit>,
    private val wakeups: Flow<Unit>?,
    private val heartbeatLease: Duration,
    private val acpBridges: AcpBridgeRegistry?,
    private val isAcpRunner: suspend (AgentId) -> Boolean,
    private val segmentLimit: Duration = 90.seconds,
) {
    private suspend fun prompt(host: AgentCliHostKey?): AcpPromptScope? {
        if (host == null || host.terminalId != null) return null
        val generation = host.connectionGeneration ?: return null
        if (!isAcpRunner(host.agentId)) return null
        val live = acpBridges?.currentLiveAttachment(
            host.agentId, host.invocationId, host.environmentId.value, generation.value,
        ) ?: rejectBusiness(BusinessErrorCode.FORBIDDEN)
        val (scope, status) = turns.inspectCurrentAcpPromptScope(host.agentId)
            ?: rejectBusiness(BusinessErrorCode.UNAVAILABLE)
        if (status != AcpScopeStatus.Open || scope.invocationId != host.invocationId ||
            scope.attachmentGeneration != live.attachmentGeneration
        ) rejectBusiness(BusinessErrorCode.UNAVAILABLE)
        return scope
    }

    suspend fun open(context: CliContext, args: CliArguments): CliResult.Stream {
        val ids = args.values("--event")
        val timeout = args.option("--timeout")?.toLong()?.seconds
        val scope = prompt(context.host)
        val handle = UUID.randomUUID().toString()
        if (scope == null) {
            if (ids.isEmpty()) cliUsage("External event await requires at least one --event ID.")
            return external(store.registerExternalWait(context.waitPrincipal, ids, timeout, homeEventReader, handle))
        }
        if (timeout == null) cliUsage("Managed ACP event await requires --timeout SEC.")
        val wait = store.registerAcpWait(
            context.waitPrincipal, checkNotNull(context.host).agentId, scope.epoch, scope.turnClock,
            scope.leaseId.value, scope.promptSeq, scope.invocationId, scope.attachmentGeneration,
            ids, timeout, homeEventReader, handle,
        ) as RegisterAcpWaitResult.Attached
        return managed(wait.record, scope, wait.ticket, wait.remainingActiveMs)
    }

    suspend fun resume(context: CliContext, cursor: CliResumeCursor.EventAwait): CliResult.Stream {
        val id = AwaitId(cursor.awaitId)
        val row = store.readWaitRecord(id) ?: rejectBusiness(BusinessErrorCode.CURSOR_EXPIRED)
        val observer = row.mode == EventWaitMode.External && row.principal == context.askObserverPrincipal
        val principal = if (observer) context.askObserverPrincipal else context.waitPrincipal
        if (row.principal != principal) rejectBusiness(BusinessErrorCode.FORBIDDEN)
        val scope = if (row.mode == EventWaitMode.Acp) {
            prompt(context.host) ?: rejectBusiness(BusinessErrorCode.FORBIDDEN)
        } else null
        val ask = observer || row.mode == EventWaitMode.AskCreator
        // All bridge/Redis I/O precedes the PG claim. The callback only compares immutable coordinates.
        val result = store.resumeOrClaimWait(id, cursor.attachVersion, principal, UUID.randomUUID().toString()) { w, host ->
            scope != null && w.agentId == context.host?.agentId && w.matches(scope) &&
                host.invocationId == scope.invocationId && host.attachmentGeneration == scope.attachmentGeneration
        }
        return when (result) {
            is ResumeEventAwaitResult.ReadOnlyResolved -> result.outcome.cliOutput(ask).stream()
            is ResumeEventAwaitResult.PureReconnect -> CliResult.Stream(flowOf(
                reconnect(id, result.nextAttachVersion, result.remainingMs),
            ))
            is ResumeEventAwaitResult.Claimed -> if (scope == null) segment(result.record, result.ticket, ask)
                else managed(result.record, scope, result.ticket, result.remainingActiveMs)
            ResumeEventAwaitResult.ActiveConflict -> cliBusinessFailure(BusinessErrorCode.BUSY).stream()
        }
    }

    fun external(result: RegisterExternalWaitResult, ask: Boolean = false): CliResult.Stream = when (result) {
        is RegisterExternalWaitResult.ImmediateResult -> result.outcome.cliOutput(ask).stream()
        is RegisterExternalWaitResult.Attached -> segment(result.record, result.ticket, ask)
    }

    private suspend fun managed(
        record: EventAwaitRecord, scope: AcpPromptScope, ticket: AcpWaitTicket, remainingMs: Long,
    ): CliResult.Stream {
        val started = TimeSource.Monotonic.markNow()
        val agent = checkNotNull(record.agentId)
        suspend fun arm(ms: Long) = turns.armOrResumeAcpWait(agent, scope, record.awaitId, ticket, ms)
        val status = try {
            arm(remainingMs)
        } catch (lost: Exception) {
            currentCoroutineContext().ensureActive()
            // A lost Redis reply is ambiguous. Only retry this exact, still-active PG ticket;
            // Redis confirms a matching live ticket without extending it or reviving a pause.
            val current = store.readWaitRecord(record.awaitId)
            val left = remainingMs - started.elapsedNow().inWholeMilliseconds
            if (current == null || current.consumedAt != null || current.attachVersion != ticket.attachVersion ||
                current.attachSeq != ticket.attachSeq || current.attachHandle != ticket.attachHandle || left <= 0L
            ) rejectBusiness(BusinessErrorCode.CURSOR_EXPIRED)
            arm(left)
        }
        when (status) {
            AcpWaitArmResult.Armed, AcpWaitArmResult.AlreadyLiveSameTicket -> Unit
            else -> rejectBusiness(BusinessErrorCode.CURSOR_EXPIRED)
        }
        return segment(record, ticket, ask = false, scope = scope)
    }

    fun segment(
        record: EventAwaitRecord, ticket: AcpWaitTicket, ask: Boolean, scope: AcpPromptScope? = null,
    ): CliResult.Stream {
        val id = record.awaitId
        val agent = record.agentId
        val gate = Mutex()
        var detached = false
        var winner = false
        suspend fun pause(): Boolean {
            if (scope == null) return true
            return when (turns.pauseAcpWait(checkNotNull(agent), scope, id, ticket)) {
                AcpWaitPauseResult.Paused -> true
                AcpWaitPauseResult.AlreadyWinner -> { winner = true; false }
                else -> rejectBusiness(BusinessErrorCode.CURSOR_EXPIRED)
            }
        }
        suspend fun disconnect() = withContext(NonCancellable) {
            gate.withLock {
                if (!detached && !winner) {
                    try {
                        if (pause()) store.disconnectAttachment(id, ticket)
                    } catch (failure: Exception) {
                        logger.warn(failure) { "Wait $id left for attachment recovery" }
                    }
                    detached = true
                }
            }
        }
        suspend fun inspect(): CliResult.Text? {
            if (scope == null) return store.inspectAndResolveExternalOrAskWait(id)?.cliOutput(ask)
            // A frozen ACP result still belongs to the prompt host, including during cancellation.
            val current = store.readWaitRecord(id)
            if (current == null || current.consumedAt != null) return CliResult.Text("")
            val state = turns.inspectCurrentAcpPromptScope(checkNotNull(agent))
            if (state?.first != scope || state.second == AcpScopeStatus.SealedEmpty) return CliResult.Text("")
            return null
        }
        suspend fun heartbeat(): CliResult.Text? = gate.withLock {
            if (detached || winner) return@withLock null
            val pg = store.heartbeatWait(id, ticket)
            if (scope == null) pg.resolvedOutcome?.let { return@withLock it.cliOutput(ask) }
            if (!pg.renewed) return@withLock inspect() ?: cliBusinessFailure(BusinessErrorCode.CURSOR_EXPIRED)
            if (scope != null) {
                when (turns.heartbeatAcpWait(checkNotNull(agent), scope, id, ticket, pg.remainingActiveMs)) {
                    AcpWaitHeartbeatResult.Renewed -> Unit
                    AcpWaitHeartbeatResult.AlreadyWinner -> winner = true
                    else -> return@withLock cliBusinessFailure(BusinessErrorCode.CURSOR_EXPIRED)
                }
            }
            null
        }
        suspend fun awaitResult(): CliResult.Text = coroutineScope {
            val done = CompletableDeferred<CliResult.Text>()
            val renew = launch {
                while (isActive) {
                    delay(heartbeatLease / 3)
                    heartbeat()?.let { done.complete(it); return@launch }
                }
            }
            val read = launch {
                while (isActive) {
                    inspect()?.let { done.complete(it); return@launch }
                    if (wakeups == null) delay(1.seconds) else withTimeoutOrNull(1.seconds) { wakeups.first() }
                }
            }
            try { done.await() } finally { renew.cancel(); read.cancel() }
        }
        var cutResult: CliResult.Text? = null
        val segment = eventWaitSegment(
            timeoutAt = null, shutdown = draining, maxSegment = segmentLimit,
            reconnectPayload = {
                val handoff = withContext(NonCancellable) {
                    gate.withLock {
                        if (!pause()) return@withLock null
                        store.handoffSegment(id, ticket).also { detached = true }
                    }
                }
                when (handoff) {
                    is SegmentHandoffResult.HandedOff -> CliJson.encodeToJsonElement(
                        CliStreamFrame.Reconnect.serializer(), reconnect(id, handoff.nextAttachVersion, handoff.remainingMs),
                    )
                    is SegmentHandoffResult.AlreadyResolved -> {
                        cutResult = handoff.outcome.cliOutput(ask)
                        JsonNull
                    }
                    SegmentHandoffResult.TicketMismatch -> rejectBusiness(BusinessErrorCode.CURSOR_EXPIRED)
                    null -> {
                        // Winner: never clear PG or return a cursor. The host normally cancels this request.
                        while (inspect() == null) delay(1.seconds)
                        cutResult = CliResult.Text("")
                        JsonNull
                    }
                }
            },
            awaitResult = { awaitResult() },
        )
        val frames = segment.transform<EventWaitFrame<CliResult.Text>, CliStreamFrame?> { frame ->
            when (frame) {
                EventWaitFrame.KeepAlive -> emit(null)
                is EventWaitFrame.Result -> sendResult(frame.value)
                is EventWaitFrame.Reconnect -> {
                    val result = cutResult
                    if (result != null) sendResult(result)
                    else emit(CliJson.decodeFromJsonElement(CliStreamFrame.Reconnect.serializer(), frame.payload))
                }
            }
        }.catch { failure ->
            if (failure !is Exception) throw failure
            currentCoroutineContext().ensureActive()
            disconnect()
            sendResult(failure.waitFailure())
        }
        return CliResult.Stream(frames, onDisconnect = { flushed -> if (!flushed) disconnect() })
    }
}
