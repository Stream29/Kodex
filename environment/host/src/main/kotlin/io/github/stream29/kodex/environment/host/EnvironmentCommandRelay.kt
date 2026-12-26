package io.github.stream29.kodex.environment.host

import io.github.oshai.kotlinlogging.KotlinLogging
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.env.protocol.ConnectionGeneration
import io.github.stream29.kodex.env.protocol.DisconnectReason
import io.github.stream29.kodex.env.protocol.EnvironmentCallOutcome
import io.github.stream29.kodex.env.protocol.EnvironmentId
import io.github.stream29.kodex.env.protocol.EnvironmentOperation
import io.github.stream29.kodex.env.protocol.ExecutionCallId
import io.github.stream29.kodex.env.protocol.NotDispatchedReason
import io.github.stream29.kodex.env.protocol.RemoteCallState
import io.github.stream29.kodex.env.protocol.StdioMcpDispatchAdmission
import io.github.stream29.kodex.identity.UserContext
import io.github.stream29.kodex.identity.currentUser
import io.github.stream29.kodex.identity.userContextElement
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.TimeSource
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.ReceiveChannel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.supervisorScope
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

private val relayLogger = KotlinLogging.logger {}
private const val SlowAcpRelayThresholdMs: Long = 3_000L
private val AcpRelayAttemptSequence = AtomicLong(0L)

private fun anonymousRelayAcpBridgeToken(bridgeId: String): String {
    if (bridgeId.isEmpty()) return "none"
    val digest = MessageDigest.getInstance("SHA-256").digest(bridgeId.toByteArray(Charsets.UTF_8))
    val chars = CharArray(12)
    val hex = "0123456789abcdef"
    for (i in 0 until 6) {
        val b = digest[i].toInt() and 0xff
        chars[i * 2] = hex[b ushr 4]
        chars[i * 2 + 1] = hex[b and 0x0f]
    }
    return String(chars)
}

private fun emitAcpRelaySummaryIfNeeded(
    role: String,
    bridgeToken: String,
    generationRelation: String,
    ownerResult: String,
    forward: String,
    lastCompletedStage: String,
    elapsedMs: Long,
    outcome: String,
) {
    if (outcome == "ok" && elapsedMs < SlowAcpRelayThresholdMs) return
    val attemptToken = "acpr-${AcpRelayAttemptSequence.incrementAndGet()}"
    val msg = "acp_bridge_relay attemptToken=$attemptToken bridgeToken=$bridgeToken role=$role " +
        "generationRelation=$generationRelation ownerResult=$ownerResult retirePollCount=0 " +
        "forward=$forward lastCompletedStage=$lastCompletedStage elapsedMs=$elapsedMs outcome=$outcome"
    if (outcome == "ok") relayLogger.info { msg } else relayLogger.warn { msg }
}

internal class RelayCallerCancelled : CancellationException("Cancelled by remote caller")

internal const val MaxActiveRelayCommandsPerEnvironment = 8

/**
 * Per-channel heap-byte budget held only from stream claim until WebSocket send settles.
 * Short synchronized updates avoid cross-environment head-of-line blocking: small frames
 * that fit are admitted immediately (First-Fit), while release grants queued waiters in FIFO
 * order inside the same lock. Frames larger than [maxBytes] run exclusively when idle.
 */
internal class RelayByteBudget(private val maxBytes: Long) {
    init {
        require(maxBytes >= 0L) { "maxBytes must be non-negative: $maxBytes" }
    }

    private class Waiter(val bytes: Long) {
        val deferred = CompletableDeferred<Unit>()
        var granted = false
    }

    private val lock = Any()
    private var activeCount: Int = 0
    private var usedBytes: Long = 0L
    private val waiters = ArrayDeque<Waiter>()

    private fun canAdmitLocked(safeBytes: Long): Boolean =
        activeCount == 0 || (usedBytes <= maxBytes && safeBytes <= maxBytes - usedBytes)

    private fun releaseLocked(safeBytes: Long): List<CompletableDeferred<Unit>> {
        check(activeCount > 0 && usedBytes >= safeBytes) {
            "RelayByteBudget underflow: activeCount=$activeCount, usedBytes=$usedBytes, release=$safeBytes"
        }
        activeCount--
        usedBytes -= safeBytes
        val granted = mutableListOf<CompletableDeferred<Unit>>()
        while (waiters.isNotEmpty() && canAdmitLocked(waiters.first().bytes)) {
            val next = waiters.removeFirst()
            next.granted = true
            activeCount++
            usedBytes += next.bytes
            granted.add(next.deferred)
        }
        return granted
    }

    private fun release(safeBytes: Long) {
        val toWake = synchronized(lock) { releaseLocked(safeBytes) }
        toWake.forEach { it.complete(Unit) }
    }

    private fun cancelWaiter(waiter: Waiter, safeBytes: Long) {
        val toWake = synchronized(lock) {
            if (waiter.granted) {
                releaseLocked(safeBytes)
            } else {
                waiters.remove(waiter)
                emptyList()
            }
        }
        toWake.forEach { it.complete(Unit) }
    }

    suspend fun <T> withBytes(
        bytes: Long,
        cancelled: Deferred<Unit>? = null,
        block: suspend () -> T,
    ): T? {
        currentCoroutineContext().ensureActive()
        if (cancelled?.isCompleted == true) return null
        val safeBytes = bytes.coerceAtLeast(0L)
        val waiter: Waiter? = synchronized(lock) {
            if (canAdmitLocked(safeBytes)) {
                activeCount++
                usedBytes += safeBytes
                null
            } else {
                Waiter(safeBytes).also { waiters.addLast(it) }
            }
        }
        var acquired = waiter == null
        try {
            if (waiter != null) {
                val gotPermit = try {
                    if (cancelled == null) {
                        waiter.deferred.await()
                        true
                    } else {
                        select {
                            waiter.deferred.onAwait { true }
                            cancelled.onAwait { false }
                        }
                    }
                } catch (cancel: CancellationException) {
                    cancelWaiter(waiter, safeBytes)
                    throw cancel
                }
                if (!gotPermit) {
                    cancelWaiter(waiter, safeBytes)
                    return null
                }
                acquired = true
            }
            currentCoroutineContext().ensureActive()
            if (cancelled?.isCompleted == true) return null
            return block()
        } finally {
            if (acquired) release(safeBytes)
        }
    }

    internal data class BudgetSnapshot(val activeCount: Int, val usedBytes: Long, val waiterCount: Int)

    internal fun snapshotForTest(): BudgetSnapshot = synchronized(lock) {
        BudgetSnapshot(activeCount, usedBytes, waiters.size)
    }
}

// Never serialize DispatchCall or AcpBridgeOpen: both may contain owner-issued credentials.
@Serializable
internal data class EnvironmentCommandRequest(
    val caller: UserContext,
    val callId: ExecutionCallId,
    val operation: EnvironmentOperation,
    val agentId: AgentId?,
    val invocationId: String?,
    val stdioAdmission: StdioMcpDispatchAdmission?,
)

@Serializable
internal data class CallReply(
    val outcome: EnvironmentCallOutcome? = null,
    val disconnect: DisconnectReason? = null,
    val message: String = "",
) {
    fun state(generation: ConnectionGeneration): RemoteCallState = when {
        outcome != null -> outcomeToRemoteCallState(outcome)
        disconnect != null -> RemoteCallState.FailedDisconnectedUnknownOutcome(generation, disconnect, message)
        else -> unavailable(message)
    }
}

internal fun RemoteCallState.reply(): CallReply = when (this) {
    is RemoteCallState.Succeeded -> CallReply(EnvironmentCallOutcome.Succeeded(result))
    is RemoteCallState.FailedToolError -> CallReply(EnvironmentCallOutcome.ToolError(message, code))
    is RemoteCallState.CancelledByBackend -> CallReply(EnvironmentCallOutcome.Cancelled(reason))
    is RemoteCallState.FailedNotDispatched -> CallReply(message = message)
    is RemoteCallState.FailedDisconnectedUnknownOutcome -> CallReply(disconnect = reason, message = message)
}

private fun unavailable(message: String) =
    RemoteCallState.FailedNotDispatched(NotDispatchedReason.EnvironmentOffline, message)

public fun interface EnvironmentCommandStore {
    public fun route(id: EnvironmentId, owner: EnvironmentOwner, ttl: Long): CommandRoute
}

/** An accepted submission includes replays. Only [NotDispatched] rules out side effects. */
public enum class CommandEnqueueResult {
    Enqueued,
    NotDispatched,
    Unknown,
}

/** Only metadata is retained while waiting for space. Empty still confirms the exact lease. */
public sealed interface CommandPeek {
    public data class Head(
        public val entryId: String, public val key: String, public val kind: String, public val bytes: Long,
    ) : CommandPeek
    public data object Empty : CommandPeek
    public data object LostOwner : CommandPeek
}

/** Recheck the lease after waiting. A skipped entry is gone, not a reason to retire the socket. */
public sealed interface CommandClaim {
    public data class Claimed(public val payload: String) : CommandClaim
    public data object Skipped : CommandClaim
    public data object LostOwner : CommandClaim
}

/** A single-use claim per attempt. Enqueue, admission and reply must fence on the exact lease. */
public interface CommandRoute {
    public val stream: String
    /** Registers a fresh request before [block] can enqueue it. Wakeups only signal a need to read [reply]. */
    public suspend fun <T> withCallReply(block: suspend (key: String, wakeups: ReceiveChannel<Unit>) -> T): T
    public suspend fun enqueue(key: String, kind: String, payload: String): CommandEnqueueResult
    public suspend fun missing(keys: Array<String>): List<String>
    public suspend fun peek(): CommandPeek
    public suspend fun reply(key: String): String?
    public suspend fun release(key: String)
    public suspend fun claim(key: String, entryId: String): CommandClaim
    public suspend fun admit(key: String): Boolean
    public suspend fun finish(key: String, reply: String)
}

internal val EnvironmentChannel.recheck: Long get() = minOf(1_000L, (config.deadTimeoutMillis / 3).coerceAtLeast(1L))

private suspend fun Exception.rethrowRelayCancellation() {
    if (this is CancellationException && (this !is TimeoutCancellationException || !currentCoroutineContext().isActive)) {
        throw this
    }
}

// A caller missing a receipt can verify only the environment. The former owner also knows
// the device token and generation; check revocation first since it invalidates both.
private suspend fun EnvironmentChannel.classifyRelayDisconnect(
    environmentId: EnvironmentId, live: LiveAgentSession? = null,
): EnvironmentDisconnect {
    val budget = if (live == null) recheck else minOf(SessionCleanupTimeoutMillis, config.deadTimeoutMillis)
    return classifyWithin(budget, live != null, { failure ->
        relayLogger.warn(diagnostics.forLog(failure)) { "Could not classify relay disconnect for $environmentId." }
        diagnostics.describe(failure)
    }) {
            runInterruptible(store.ioDispatcher) {
                relayDisconnect(
                    store.isEnvironmentRevoked(environmentId), { live?.let { auth.isTokenActive(it.tokenId) } },
                    current = { store.isCurrentGeneration(environmentId, checkNotNull(live).generation) },
                ).also {
                    if (live == null && it.reason == DisconnectReason.SocketClosed) {
                        relayLogger.warn { "Missing remote dispatch receipt for $environmentId; no environment revocation confirmed." }
                    }
                }
            }
    }
}

internal suspend fun classifyWithin(
    budget: Long, owner: Boolean, describe: (Exception) -> String, lookup: suspend () -> EnvironmentDisconnect,
): EnvironmentDisconnect = try {
    withTimeout(budget) { lookup() }
} catch (failure: Exception) {
    failure.rethrowRelayCancellation()
    val message = if (!owner) "Revocation check failed" else "Environment owner lease lost in Redis; ownership classification failed"
    EnvironmentDisconnect(DisconnectReason.SocketClosed, "$message: ${describe(failure)}")
}

internal inline fun relayDisconnect(revoked: Boolean, tokenActive: () -> Boolean?, current: () -> Boolean): EnvironmentDisconnect =
    when (if (revoked) false else tokenActive()) {
        false ->
            EnvironmentDisconnect(DisconnectReason.EnvironmentRevoked, "Environment or device token was revoked.")
        null -> EnvironmentDisconnect(DisconnectReason.SocketClosed)
        true -> if (!current()) EnvironmentDisconnect(
            DisconnectReason.GenerationSuperseded, "Environment ownership was superseded by a newer generation.",
        ) else EnvironmentDisconnect(DisconnectReason.SocketClosed, "Environment owner lease expired or lost in Redis.")
    }

private suspend fun EnvironmentChannel.detachLostOwnership(live: LiveAgentSession) {
    if (live.closed) return
    val disconnect = classifyRelayDisconnect(live.environmentId, live)
    detachSession(
        live, disconnect.reason, disconnect.details,
        revokeAllEnvironmentCredentials = disconnect.reason == DisconnectReason.EnvironmentRevoked,
    )
}

// Disconnect cleanup cannot wait for the sending slots held by the very jobs it just cancelled.
private val disconnectFlushPermits = Semaphore(32)

internal fun disconnectFlushTimeout(recheck: Long): Long = minOf(SessionCleanupTimeoutMillis, recheck)

internal suspend fun EnvironmentChannel.flushRelayedCallFailures(
    live: LiveAgentSession, replies: List<Pair<String, RemoteCallState>>,
) = coroutineScope {
    val route = commands.route(live.environmentId, live.owner(replicaId), config.deadTimeoutMillis)
    flushRelayFailures(replies, route::finish) { key, failure ->
        relayLogger.warn(diagnostics.forLog(failure)) { "Failed to flush disconnect for $key." }
    }
}

internal suspend fun flushRelayFailures(
    replies: List<Pair<String, RemoteCallState>>, finish: suspend (String, String) -> Unit,
    report: (String, Exception) -> Unit,
) = coroutineScope {
    for ((key, state) in replies) launch {
        disconnectFlushPermits.withPermit {
            try {
                finish(key, Json.encodeToString(state.reply()))
            } catch (failure: Exception) {
                failure.rethrowRelayCancellation()
                report(key, failure)
            }
        }
    }
}

public suspend fun EnvironmentChannel.forwardAcpOpen(liveOwner: EnvironmentOwner, request: AcpOpenRequest) {
    val startedAt = TimeSource.Monotonic.markNow()
    val forward = if (liveOwner.replicaId == replicaId) "local" else "remote"
    val bridgeToken = anonymousRelayAcpBridgeToken(request.bridgeId)
    var lastCompletedStage = "init"
    var ownerResult = "unknown"
    var outcome = "ok"
    try {
        check(request.caller == currentUser() && liveOwner.permits(request.caller)) { "Environment unavailable." }
        lastCompletedStage = "authorized"
        if (liveOwner.replicaId == replicaId) {
            val live = synchronized(stateLock) {
                liveSessions[request.environmentId]?.takeIf { it.phase == SessionPhase.Live && it.owner(replicaId) == liveOwner }
            }
            if (live == null) {
                ownerResult = "rejected"
                error("The environment connection changed or the ACP open request expired.")
            }
            lastCompletedStage = "local_session_resolved"
            openAcp(live, request)
            ownerResult = "opening"
            lastCompletedStage = "local_dispatched"
            return
        }
        val route = commands.route(request.environmentId, liveOwner, config.deadTimeoutMillis)
        val result = route.enqueue("${route.stream}:acp:${request.bridgeId}", "open", Json.encodeToString(request))
        lastCompletedStage = "enqueued_${result.name.lowercase()}"
        ownerResult = if (result == CommandEnqueueResult.Enqueued) "opening" else "rejected"
        result.requireAcpEnqueued()
        lastCompletedStage = "remote_enqueued"
    } catch (failure: Throwable) {
        if (ownerResult == "unknown") ownerResult = "rejected"
        outcome = if (failure is CancellationException) "cancelled" else "failed_${failure::class.simpleName ?: "error"}"
        throw failure
    } finally {
        emitAcpRelaySummaryIfNeeded(
            role = "forward",
            bridgeToken = bridgeToken,
            generationRelation = "same",
            ownerResult = ownerResult,
            forward = forward,
            lastCompletedStage = lastCompletedStage,
            elapsedMs = startedAt.elapsedNow().inWholeMilliseconds,
            outcome = outcome,
        )
    }
}

internal fun CommandEnqueueResult.requireAcpEnqueued() {
    check(this == CommandEnqueueResult.Enqueued) {
        "The environment connection changed or the ACP open request expired."
    }
}

internal suspend fun CommandEnqueueResult.relayState(
    generation: ConnectionGeneration, classify: suspend () -> EnvironmentDisconnect, receipt: suspend () -> String?,
): RemoteCallState {
    if (this == CommandEnqueueResult.NotDispatched) return unavailable("Environment connection changed before dispatch.")
    if (this == CommandEnqueueResult.Unknown) return unknownRelayState(generation)
    return when (val status = receipt()) {
        "offline" -> unavailable("Environment disconnected before dispatch.")
        "pending" -> unknownRelayState(generation)
        null -> unknownRelayState(generation, classify())
        else -> Json.decodeFromString<CallReply>(status).state(generation)
    }
}

private fun unknownRelayState(generation: ConnectionGeneration, disconnect: EnvironmentDisconnect? = null) =
    RemoteCallState.FailedDisconnectedUnknownOutcome(
        generation, disconnect?.reason ?: DisconnectReason.SocketClosed,
        "Lost the remote dispatch receipt; the action may have executed." + disconnect?.details?.let { " $it" }.orEmpty(),
    )

internal suspend fun EnvironmentChannel.relayEnvironmentCommand(
    environmentId: EnvironmentId,
    owner: EnvironmentOwner,
    callId: ExecutionCallId,
    operation: EnvironmentOperation,
    agentId: AgentId?,
    invocationId: String?,
    stdioAdmission: StdioMcpDispatchAdmission?,
): RemoteCallState {
    val route = commands.route(environmentId, owner, config.deadTimeoutMillis)
    val payload = Json.encodeToString(EnvironmentCommandRequest(currentUser(), callId, operation, agentId, invocationId, stdioAdmission))
    return route.withCallReply { key, wakeups ->
        try {
            route.enqueue(key, "call", payload).relayState(owner.generation, { classifyRelayDisconnect(environmentId) }) {
                var status = route.reply(key)
                while (status == "pending") {
                    val wakeup = withTimeoutOrNull(recheck) { wakeups.receiveCatching() }
                    // A reply may already have been stored when the subscription closed.
                    status = route.reply(key)
                    if (wakeup?.isClosed == true) break
                }
                status
            }
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (failure: Exception) {
            relayLogger.warn(diagnostics.forLog(failure)) { "Remote dispatch receipt failed for $environmentId." }
            unknownRelayState(owner.generation)
        } finally {
            // An interrupted XADD is ambiguous too. Invalidate the attempt even if its receipt was lost.
            withContext(NonCancellable) {
                try {
                    withTimeoutOrNull(recheck) { route.release(key) }
                } catch (failure: Exception) {
                    relayLogger.warn(diagnostics.forLog(failure)) { "Remote dispatch cleanup deferred to expiry." }
                }
            }
        }
    }
}

private const val InitialRelayBackoffMillis = 200L
private const val MaxRelayBackoffMillis = 2_000L

/** Each subscription owns its retry delay. Return true from [poll] to drain another head immediately. */
private suspend fun EnvironmentChannel.followRelay(
    live: LiveAgentSession,
    channel: String,
    idleMillis: Long,
    pollWhileUnsubscribed: Boolean = false,
    poll: suspend () -> Boolean,
) {
    pollRelay(
        live, idleMillis, pollWhileUnsubscribed,
        withSubscription = { owners.withSubscription(channel, capacity = 1, block = it) },
        onFailure = { relayLogger.warn(diagnostics.forLog(it)) { "Relay read failed on $channel; retrying." } },
        poll = poll,
    )
}

internal suspend fun pollRelay(
    live: LiveAgentSession, idleMillis: Long, pollWhileUnsubscribed: Boolean,
    withSubscription: suspend (suspend (ReceiveChannel<*>) -> Unit) -> Unit,
    onFailure: (Exception) -> Unit, poll: suspend () -> Boolean,
) {
    var backoff = InitialRelayBackoffMillis
    suspend fun pause() {
        // A stale wakeup must not defeat the delay after a failed Redis command.
        delay(backoff)
        backoff = minOf(MaxRelayBackoffMillis, backoff * 2)
    }
    suspend fun report(failure: Exception) {
        failure.rethrowRelayCancellation()
        onFailure(failure)
    }
    while (!live.closed) {
        currentCoroutineContext().ensureActive()
        try {
            withSubscription { signals ->
                while (!live.closed) {
                    currentCoroutineContext().ensureActive()
                    val more = try {
                        poll()
                    } catch (failure: Exception) {
                        report(failure)
                        pause()
                        continue
                    }
                    if (live.closed) break
                    if (!more && withTimeoutOrNull(idleMillis) { signals.receiveCatching().isClosed } == true) break
                    backoff = InitialRelayBackoffMillis
                }
            }
        } catch (failure: Exception) {
            report(failure)
        }
        if (live.closed) return
        if (pollWhileUnsubscribed) {
            try {
                poll()
            } catch (failure: Exception) {
                report(failure)
            }
        }
        pause()
    }
}

// The claim owns capacity until dispatch hands the frame to the writer. Authority
// checks on lease loss must happen after returning that capacity.
internal suspend fun RelayByteBudget.processClaim(
    bytes: Long, cancelled: Deferred<Unit>, claim: suspend () -> CommandClaim,
    dispatch: suspend (String) -> Unit,
): Boolean? = withBytes(bytes, cancelled) {
    when (val result = claim()) {
        CommandClaim.LostOwner -> false
        CommandClaim.Skipped -> true
        is CommandClaim.Claimed -> {
            dispatch(result.payload)
            true
        }
    }
}

private class PendingRelayHead(
    val key: String,
    val cancelled: CompletableDeferred<Unit> = CompletableDeferred(),
)

internal suspend fun EnvironmentChannel.runEnvironmentCommands(live: LiveAgentSession): Unit = supervisorScope {
    val route = commands.route(live.environmentId, live.owner(replicaId), config.deadTimeoutMillis)
    val active = ConcurrentHashMap<String, Job>()
    val slotFreed = Channel<Unit>(Channel.CONFLATED)
    val pendingHead = AtomicReference<PendingRelayHead?>(null)
    var droppedEntryId: String? = null

    suspend fun cleanupDeadHead(head: CommandPeek.Head): Boolean =
        when (route.claim(head.key, head.entryId)) {
            CommandClaim.LostOwner -> {
                detachLostOwnership(live)
                false
            }
            CommandClaim.Skipped, is CommandClaim.Claimed -> true
        }

    suspend fun awaitSlot(cancelled: Deferred<Unit>): Boolean {
        while (active.size >= MaxActiveRelayCommandsPerEnvironment && !live.closed) {
            currentCoroutineContext().ensureActive()
            val wokeForSlot = select {
                slotFreed.onReceive { true }
                cancelled.onAwait { false }
            }
            if (!wokeForSlot) return false
        }
        return !live.closed
    }

    suspend fun processHead(head: CommandPeek.Head): Boolean {
        val (entryId, key, kind, bytes) = head
        if (entryId == droppedEntryId) {
            droppedEntryId = null
            return cleanupDeadHead(head)
        }
        droppedEntryId = null

        val pending = PendingRelayHead(key)
        pendingHead.set(pending)
        try {
            if (kind == "open") {
                val startedAt = TimeSource.Monotonic.markNow()
                var bridgeToken = anonymousRelayAcpBridgeToken(key.substringAfterLast(":acp:", ""))
                var lastCompletedStage = "peeked"
                var ownerResult = "unknown"
                var outcome = "ok"
                var claimedBodyRan = false
                try {
                    val entered = relayByteBudget.processClaim(bytes, pending.cancelled, { route.claim(key, entryId) }) { payload ->
                        claimedBodyRan = true
                        lastCompletedStage = "claimed"
                        try {
                            val request = Json.decodeFromString<AcpOpenRequest>(payload)
                            bridgeToken = anonymousRelayAcpBridgeToken(request.bridgeId)
                            lastCompletedStage = "decoded"
                            if (request.environmentId != live.environmentId || !live.owner(replicaId).permits(request.caller)) {
                                ownerResult = "rejected"
                                outcome = "env_or_caller_mismatch"
                            } else {
                                lastCompletedStage = "permitted"
                                if (route.admit(key)) {
                                    lastCompletedStage = "admitted"
                                    openAcp(live, request)
                                    ownerResult = "opening"
                                    lastCompletedStage = "dispatched_local"
                                } else {
                                    ownerResult = "rejected"
                                    outcome = "admit_rejected"
                                }
                            }
                        } catch (failure: Exception) {
                            failure.rethrowRelayCancellation()
                            ownerResult = "rejected"
                            outcome = "failed_${failure::class.simpleName ?: "error"}"
                            relayLogger.warn(diagnostics.forLog(failure)) { "Relayed ACP open failed for ${live.environmentId}." }
                        }
                    }
                    when (entered) {
                        null -> {
                            droppedEntryId = entryId
                            ownerResult = "rejected"
                            outcome = "dropped_cancelled"
                        }
                        false -> {
                            ownerResult = "rejected"
                            outcome = "lost_owner"
                            detachLostOwnership(live)
                            return false
                        }
                        true -> if (!claimedBodyRan) {
                            ownerResult = "rejected"
                            outcome = "claim_skipped"
                        }
                    }
                    return true
                } catch (cancelled: CancellationException) {
                    outcome = "cancelled"
                    throw cancelled
                } finally {
                    emitAcpRelaySummaryIfNeeded(
                        role = "consume",
                        bridgeToken = bridgeToken,
                        generationRelation = "same",
                        ownerResult = ownerResult,
                        forward = "remote",
                        lastCompletedStage = lastCompletedStage,
                        elapsedMs = startedAt.elapsedNow().inWholeMilliseconds,
                        outcome = outcome,
                    )
                }
            }

            if (!awaitSlot(pending.cancelled)) {
                droppedEntryId = entryId
                return true
            }

            var immediateReply: CallReply? = null
            var handoff: EnqueuedDispatch? = null
            var cancelledAfterEnqueue = false

            val entered = relayByteBudget.processClaim(bytes, pending.cancelled, { route.claim(key, entryId) }) { payload ->
                val settled = CompletableDeferred<Unit>()
                val enqueuedRef = AtomicReference<EnqueuedDispatch?>(null)
                try {
                    val request = Json.decodeFromString<EnvironmentCommandRequest>(payload)
                    when (
                        val enqueueResult = enqueueRelayedCallWithCancellation(
                            live, request, key, route, pending.cancelled, settled, enqueuedRef,
                        )
                    ) {
                        null -> {
                            val already = enqueuedRef.get()
                            if (already != null) {
                                cancelledAfterEnqueue = true
                                cancelEnqueuedCall(already, RelayCallerCancelled(), callerCancelled = true)
                                withContext(NonCancellable) { settled.await() }
                            }
                        }
                        is EnqueueDispatchResult.NotDispatched -> {
                            immediateReply = enqueueResult.state.reply()
                        }
                        is EnqueueDispatchResult.Enqueued -> {
                            val dispatch = enqueueResult.dispatch
                            val sent = select {
                                settled.onAwait { true }
                                pending.cancelled.onAwait { false }
                            }
                            if (sent && !pending.cancelled.isCompleted) {
                                handoff = dispatch
                            } else {
                                cancelledAfterEnqueue = true
                                cancelEnqueuedCall(dispatch, RelayCallerCancelled(), callerCancelled = true)
                                withContext(NonCancellable) { settled.await() }
                            }
                        }
                    }
                } catch (cancel: CancellationException) {
                    val already = enqueuedRef.get()
                    if (already != null && handoff == null && !cancelledAfterEnqueue) {
                        cancelEnqueuedCall(already, cancel, callerCancelled = cancel.fromCaller(relayed = true))
                        withContext(NonCancellable) { settled.await() }
                    }
                    throw cancel
                } catch (failure: Exception) {
                    failure.rethrowRelayCancellation()
                    relayLogger.warn(diagnostics.forLog(failure)) { "Environment command failed for ${live.environmentId}." }
                    immediateReply = CallReply(
                        disconnect = DisconnectReason.SocketClosed,
                        message = "Dispatch failed: ${diagnostics.describe(failure)}",
                    )
                }
            }

            if (entered == null) {
                droppedEntryId = entryId
                return true
            }
            if (entered == false) {
                detachLostOwnership(live)
                return false
            }

            val replyToFinish = immediateReply
            if (replyToFinish != null) {
                pendingHead.compareAndSet(pending, null)
                if (!pending.cancelled.isCompleted) {
                    finishRelayedReply(live, route, key, Json.encodeToString(replyToFinish))
                }
                return true
            }

            val dispatch = handoff ?: return true
            if (pending.cancelled.isCompleted) {
                cancelEnqueuedCall(dispatch, RelayCallerCancelled(), callerCancelled = true)
                return true
            }
            // Start undispatched so awaitEnqueuedCall installs its cancellation handler before
            // active[key] becomes visible to the monitor.
            val job = launch(start = CoroutineStart.UNDISPATCHED) {
                try {
                    val state = awaitEnqueuedCall(
                        dispatch = dispatch,
                        callerCancelledOnCancel = { it.fromCaller(relayed = true) },
                    )
                    finishRelayedReply(live, route, key, Json.encodeToString(state.reply()))
                } catch (failure: Exception) {
                    failure.rethrowRelayCancellation()
                    relayLogger.warn(diagnostics.forLog(failure)) { "Environment command failed for ${live.environmentId}." }
                    finishRelayedReply(
                        live, route, key,
                        Json.encodeToString(
                            CallReply(
                                disconnect = DisconnectReason.SocketClosed,
                                message = "Dispatch failed: ${diagnostics.describe(failure)}",
                            ),
                        ),
                    )
                }
            }
            if (job.isActive) {
                active[key] = job
                job.invokeOnCompletion {
                    active.remove(key, job)
                    slotFreed.trySend(Unit)
                }
                pendingHead.compareAndSet(pending, null)
                if (pending.cancelled.isCompleted) job.cancel(RelayCallerCancelled())
            } else {
                pendingHead.compareAndSet(pending, null)
                slotFreed.trySend(Unit)
            }
            return true
        } finally {
            pendingHead.compareAndSet(pending, null)
        }
    }

    // Cancellation must not wait for a permit, a payload read or the tail of the command stream.
    val monitor = launch {
        followRelay(live, "${route.stream}:cancel", recheck, pollWhileUnsubscribed = true) {
            val head = pendingHead.get()
            val activeKeys = active.keys
            val allKeys = buildList(activeKeys.size + if (head != null) 1 else 0) {
                addAll(activeKeys)
                if (head != null && head.key !in activeKeys) add(head.key)
            }.toTypedArray()
            if (allKeys.isNotEmpty()) {
                for (key in route.missing(allKeys)) {
                    active[key]?.cancel(RelayCallerCancelled())
                    if (head != null && head.key == key) {
                        head.cancelled.complete(Unit)
                    }
                }
            }
            false
        }
    }
    try {
        followRelay(live, route.stream, config.heartbeatIntervalMillis) {
            when (val head = route.peek()) {
                CommandPeek.Empty -> false
                CommandPeek.LostOwner -> { detachLostOwnership(live); false }
                is CommandPeek.Head -> processHead(head)
            }
        }
    } finally {
        monitor.cancel()
        active.values.forEach { it.cancel() }
        slotFreed.close()
    }
}

private suspend fun EnvironmentChannel.enqueueRelayedCallWithCancellation(
    live: LiveAgentSession,
    request: EnvironmentCommandRequest,
    relayKey: String,
    route: CommandRoute,
    cancelled: Deferred<Unit>,
    settled: CompletableDeferred<Unit>,
    enqueuedRef: AtomicReference<EnqueuedDispatch?>,
): EnqueueDispatchResult? = coroutineScope {
    val task = async(userContextElement(request.caller)) {
        enqueueDispatchCall(
            environmentId = live.environmentId,
            operation = request.operation,
            agentId = request.agentId,
            callId = request.callId,
            invocationId = request.invocationId,
            exactSession = live,
            stdioAdmission = request.stdioAdmission,
            relayKey = relayKey,
            admitRelay = {
                if (cancelled.isCompleted) false else route.admit(relayKey)
            },
            settled = settled,
        ).also {
            if (it is EnqueueDispatchResult.Enqueued) enqueuedRef.set(it.dispatch)
        }
    }
    val outcome = select<EnqueueDispatchResult?> {
        task.onAwait { it }
        cancelled.onAwait { null }
    }
    if (outcome != null) {
        outcome
    } else {
        task.cancel(RelayCallerCancelled())
        task.join()
        null
    }
}

private val unknownFallbackJson = Json.encodeToString(
    CallReply(
        disconnect = DisconnectReason.SocketClosed,
        message = "Lost the remote dispatch receipt after reply commit budget exhausted; the action may have executed.",
    ),
)

private suspend fun EnvironmentChannel.finishRelayedReply(
    live: LiveAgentSession, route: CommandRoute, key: String, replyJson: String,
) {
    commitRelayReply(
        live, replyJson, timeSource, config.deadTimeoutMillis, recheck,
        finish = { route.finish(key, it) },
        report = { relayLogger.warn(diagnostics.forLog(it)) { "Could not commit relay reply for $key." } },
    ) { failure ->
        relayLogger.warn(diagnostics.forLog(failure)) { "Relay reply fallback failed for $key." }
        detachSession(
            live, DisconnectReason.SocketClosed, "Relay reply commit budget exhausted: ${diagnostics.describe(failure)}",
        )
    }
}

internal suspend fun commitRelayReply(
    live: LiveAgentSession, replyJson: String, timeSource: TimeSource.WithComparableMarks,
    timeoutMillis: Long, recheck: Long, finish: suspend (String) -> Unit,
    report: (Exception) -> Unit, retire: suspend (Exception) -> Unit,
) {
    val budget = timeoutMillis.milliseconds
    val deadline = timeSource.markNow() + budget
    var backoff = minOf(InitialRelayBackoffMillis.milliseconds, budget / 4)
    while (!live.closed) {
        currentCoroutineContext().ensureActive()
        val remaining = deadline - timeSource.markNow()
        if (remaining <= Duration.ZERO) break
        try {
            withTimeout(remaining) { finish(replyJson) }
            return
        } catch (failure: Exception) {
            failure.rethrowRelayCancellation()
            report(failure)
        }
        delay(minOf(backoff, deadline - timeSource.markNow()))
        backoff = minOf(MaxRelayBackoffMillis.milliseconds, backoff * 2)
    }
    if (live.closed) return
    currentCoroutineContext().ensureActive()
    // The same fence protects a previously committed reply whose acknowledgement was lost.
    // If even a small reply fails, stop renewing: the caller can otherwise renew 'running' forever.
    try {
        withTimeout(recheck) { finish(unknownFallbackJson) }
    } catch (failure: Exception) {
        failure.rethrowRelayCancellation()
        currentCoroutineContext().ensureActive()
        retire(failure)
    }
}


@Serializable
public data class AcpOpenRequest(
    public val caller: UserContext,
    public val environmentId: EnvironmentId,
    public val bridgeId: String,
    public val workerReplicaId: String,
    public val agentId: Int?,
    public val invocationId: String?,
    public val command: String,
    public val args: List<String>,
    public val backendUrl: String,
)
