package io.github.stream29.kodex.app.backend.persistence

import io.github.oshai.kotlinlogging.KotlinLogging
import io.github.stream29.kodex.agentruntime.contract.TurnNotificationCallbacks
import io.github.stream29.kodex.agentruntime.contract.TurnStreamPublishResult
import io.github.stream29.kodex.agentruntime.contract.TurnStreamSink
import io.github.stream29.kodex.agentstate.contract.AgentStreamEvent
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.AskId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommit
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommitType
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AskUserEntry
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableAssistantMessage
import io.github.stream29.kodex.agentstorage.contract.RevertClock
import io.github.stream29.kodex.agentturn.contract.TurnError
import io.github.stream29.kodex.agentturn.contract.TurnLeaseId
import io.github.stream29.kodex.agentturn.contract.TurnStream
import io.github.stream29.kodex.agentturn.redis.RedisTurnStreamAppendResult
import io.github.stream29.kodex.backend.http.BusinessJson
import io.github.stream29.kodex.openai.MessagePhase
import io.github.stream29.kodex.rpc.models.StreamingDelta
import java.util.concurrent.ConcurrentHashMap

private val streamingLogger = KotlinLogging.logger {}
private val TerminalErrorKinds: Set<String> = setOf("turn", "stop", "fail_turn")
private const val MaxCompletionDedupEntries: Int = 4096

/**
 * Explicit [TurnStreamSink] and [TurnNotificationCallbacks] adapter for Cloud Backend.
 *
 * Replaces the former TurnStore decorator: stream opening, batched atomic appending, renewal,
 * and lease-fenced closing are driven explicitly by the runtime lifecycle, and notification hook
 * events are produced directly from commit/release facts without reverse-querying PG or Redis.
 */
public class CloudTurnStreaming(
    private val streams: StreamingLogBackend,
    initialHookSink: ((CloudNotificationHookEvent) -> Unit)? = null,
) : TurnStreamSink, TurnNotificationCallbacks, AutoCloseable {
    private val active = ConcurrentHashMap<Pair<AgentId, TurnLeaseId>, Output>()
    private val finalMessages = ConcurrentHashMap<Pair<AgentId, TurnLeaseId>, PendingCompletion>()
    private val dedupLock = Any()
    private val emittedCompletions = LinkedHashSet<CompletionDedupKey>()
    @Volatile
    private var hookSink: ((CloudNotificationHookEvent) -> Unit)? = initialHookSink

    public fun setHookSink(sink: ((CloudNotificationHookEvent) -> Unit)?) {
        hookSink = sink
    }

    public fun activeStreamCount(): Int = active.size

    public fun pendingCompletionCount(): Int = finalMessages.size

    override suspend fun openStream(agentId: AgentId, leaseId: TurnLeaseId, stream: TurnStream) {
        check(streams.initialize(agentId, stream)) { "Streaming flow ID was already used." }
        active[agentId to leaseId] = Output(leaseId, stream)
    }

    override suspend fun publish(
        agentId: AgentId,
        leaseId: TurnLeaseId,
        stream: TurnStream,
        event: AgentStreamEvent,
    ): TurnStreamPublishResult {
        if (event is AgentStreamEvent.ToolStatusChanged || event is AgentStreamEvent.UnknownItem) {
            return TurnStreamPublishResult.NoDelta
        }
        val key = agentId to leaseId
        val output = active[key]?.takeIf { it.stream == stream }
            ?: return TurnStreamPublishResult.FencedRejected
        // Flush any frozen batch from a prior unknown transport failure before projecting new deltas.
        output.pendingBatch?.let { frozen ->
            val retryResult = appendBatchToStore(key, output, frozen)
            if (retryResult !is TurnStreamPublishResult.Appended &&
                retryResult !is TurnStreamPublishResult.DuplicateIdempotent
            ) {
                return retryResult
            }
            output.pendingBatch = null
        }
        val deltas = output.project(event)
        if (deltas.isEmpty()) return TurnStreamPublishResult.NoDelta
        val payloads = deltas.map { BusinessJson.encode(StreamingDelta.serializer(), it) }
        val batch = FrozenBatch(startOffset = output.confirmedOffset, payloads = payloads)
        val result = appendBatchToStore(key, output, batch)
        if (result is TurnStreamPublishResult.UnknownTransportFailure) {
            output.pendingBatch = batch
        }
        return result
    }

    /** Retries the frozen batch retained after [TurnStreamPublishResult.UnknownTransportFailure] without re-projecting. */
    public suspend fun retryPending(
        agentId: AgentId,
        leaseId: TurnLeaseId,
        stream: TurnStream,
    ): TurnStreamPublishResult {
        val key = agentId to leaseId
        val output = active[key]?.takeIf { it.stream == stream }
            ?: return TurnStreamPublishResult.FencedRejected
        val frozen = output.pendingBatch ?: return TurnStreamPublishResult.NoDelta
        val result = appendBatchToStore(key, output, frozen)
        if (result is TurnStreamPublishResult.Appended || result is TurnStreamPublishResult.DuplicateIdempotent) {
            output.pendingBatch = null
        }
        return result
    }

    private suspend fun appendBatchToStore(
        key: Pair<AgentId, TurnLeaseId>,
        output: Output,
        batch: FrozenBatch,
    ): TurnStreamPublishResult = when (
        val result = streams.appendBatch(key.first, output.leaseId, output.stream, batch.startOffset, batch.payloads)
    ) {
        is RedisTurnStreamAppendResult.Appended -> {
            output.confirmedOffset = result.nextOffset
            TurnStreamPublishResult.Appended(result.nextOffset)
        }
        is RedisTurnStreamAppendResult.DuplicateIdempotent -> {
            output.confirmedOffset = result.nextOffset
            TurnStreamPublishResult.DuplicateIdempotent(result.nextOffset)
        }
        RedisTurnStreamAppendResult.FencedRejected -> {
            active.remove(key, output)
            TurnStreamPublishResult.FencedRejected
        }
        is RedisTurnStreamAppendResult.GapOrConflict -> {
            streamingLogger.error {
                "Streaming output gap/conflict for agent=${key.first.value} lease=${output.leaseId.value} " +
                    "flow=${output.stream.flowId} offset=${batch.startOffset}: ${result.reason}"
            }
            TurnStreamPublishResult.GapOrConflict(result.reason)
        }
        is RedisTurnStreamAppendResult.UnknownTransportFailure -> {
            streamingLogger.warn(result.cause) {
                "Streaming output transport failure for agent=${key.first.value} lease=${output.leaseId.value} " +
                    "flow=${output.stream.flowId} offset=${batch.startOffset}; batch frozen for retry."
            }
            TurnStreamPublishResult.UnknownTransportFailure(result.cause)
        }
    }

    override suspend fun renewStream(agentId: AgentId, leaseId: TurnLeaseId, stream: TurnStream): Boolean {
        val output = active[agentId to leaseId]?.takeIf { it.stream == stream } ?: return false
        return streams.renew(agentId, leaseId, output.stream)
    }

    override suspend fun closeStream(agentId: AgentId, leaseId: TurnLeaseId) {
        val output = active.remove(agentId to leaseId) ?: return
        streams.closeStream(agentId, leaseId, output.stream)
    }

    override fun onCommitsCommitted(
        agentId: AgentId,
        leaseId: TurnLeaseId,
        revertClock: RevertClock,
        commitIndex: Int,
        commits: List<AgentCommit>,
    ) {
        val key = agentId to leaseId
        var lastFinalOrdinal = -1
        var lastFinalMessage: StableAssistantMessage? = null
        var clearsFinal = false
        for (ordinal in commits.indices) {
            val commit = commits[ordinal]
            when (commit.commitType) {
                AgentCommitType.Error, AgentCommitType.UserMessage -> {
                    clearsFinal = true
                    lastFinalOrdinal = -1
                    lastFinalMessage = null
                }
                AgentCommitType.AssistantMessageFinal -> {
                    clearsFinal = false
                    lastFinalOrdinal = ordinal
                    lastFinalMessage = commit as? StableAssistantMessage
                }
                else -> Unit
            }
        }
        if (lastFinalOrdinal >= 0) {
            finalMessages[key] = PendingCompletion(
                revertClock = revertClock,
                commitIndex = commitIndex,
                ordinal = lastFinalOrdinal,
                message = lastFinalMessage,
            )
        } else if (clearsFinal) {
            finalMessages.remove(key)
        }
    }

    override fun onAskUserCreated(
        agentId: AgentId,
        leaseId: TurnLeaseId,
        revertClock: RevertClock,
        entry: AskUserEntry,
    ) {
        if (entry.isPending) {
            hookSink?.invoke(CloudNotificationHookEvent.AskUserCreated(agentId, revertClock, entry.askId, entry))
        }
    }

    override fun onTurnFailed(
        agentId: AgentId,
        leaseId: TurnLeaseId,
        revertClock: RevertClock,
        error: TurnError,
    ) {
        finalMessages.remove(agentId to leaseId)
        if (error.kind in TerminalErrorKinds) {
            hookSink?.invoke(CloudNotificationHookEvent.TurnFailed(agentId, revertClock, error))
        }
    }

    override fun onTurnReverted(agentId: AgentId, leaseId: TurnLeaseId) {
        finalMessages.remove(agentId to leaseId)
    }

    override fun onTurnCompleted(agentId: AgentId, leaseId: TurnLeaseId) {
        val pending = finalMessages.remove(agentId to leaseId) ?: return
        val dedupKey = CompletionDedupKey(agentId, leaseId, pending.revertClock, pending.commitIndex)
        if (!recordCompletionDedupKey(dedupKey)) return
        hookSink?.invoke(
            CloudNotificationHookEvent.TurnCompleted(
                agentId = agentId,
                revertClock = pending.revertClock,
                commitIndex = pending.commitIndex,
                ordinal = pending.ordinal,
                message = pending.message,
            ),
        )
    }

    override fun onTurnTerminated(agentId: AgentId, leaseId: TurnLeaseId) {
        finalMessages.remove(agentId to leaseId)
        active.remove(agentId to leaseId)
    }

    override fun close() {
        active.clear()
        finalMessages.clear()
        synchronized(dedupLock) { emittedCompletions.clear() }
    }

    private fun recordCompletionDedupKey(key: CompletionDedupKey): Boolean = synchronized(dedupLock) {
        if (!emittedCompletions.add(key)) return false
        if (emittedCompletions.size > MaxCompletionDedupEntries) {
            val iterator = emittedCompletions.iterator()
            if (iterator.hasNext()) {
                iterator.next()
                iterator.remove()
            }
        }
        true
    }

    private data class PendingCompletion(
        val revertClock: RevertClock,
        val commitIndex: Int,
        val ordinal: Int,
        val message: StableAssistantMessage?,
    )

    private data class CompletionDedupKey(
        val agentId: AgentId,
        val leaseId: TurnLeaseId,
        val revertClock: RevertClock,
        val headIndex: Int,
    )

    private data class FrozenBatch(
        val startOffset: ULong,
        val payloads: List<String>,
    )

    // TurnRunner serializes callbacks. Source events may yield zero or several append-only frames.
    private class Output(
        val leaseId: TurnLeaseId,
        val stream: TurnStream,
    ) {
        var confirmedOffset: ULong = 0uL
        var pendingBatch: FrozenBatch? = null
        private var nextPart = 0u
        private var part: UInt? = null
        private var phase: MessagePhase? = null
        private var tool: Pair<String, String>? = null
        private val slotLengths = mutableMapOf<String, Int>()

        fun project(event: AgentStreamEvent): List<StreamingDelta> = buildList {
            fun end() {
                part?.let { add(StreamingDelta.PartEnded(it)) }
                part = null
                phase = null
                tool = null
                slotLengths.clear()
            }
            fun start(): UInt {
                end()
                return nextPart++.also { part = it; add(StreamingDelta.PartStarted(it)) }
            }
            fun append(slot: String, text: String, replacement: Boolean, frame: (UInt, String) -> StreamingDelta) {
                val index = part ?: return
                val length = slotLengths[slot] ?: 0
                val suffix = if (replacement) text.drop(length) else text
                slotLengths[slot] = length + suffix.length
                if (suffix.isNotEmpty()) add(frame(index, suffix))
            }
            when (event) {
                is AgentStreamEvent.MessageStarted -> {
                    start()
                    phase = event.phase ?: MessagePhase.FinalAnswer
                }
                is AgentStreamEvent.AgentMessageStarted -> {
                    start()
                    phase = MessagePhase.Commentary
                }
                is AgentStreamEvent.ReasoningStarted -> {
                    val index = start()
                    event.initialSummary?.takeIf(String::isNotEmpty)?.let { add(StreamingDelta.ReasoningDelta(index, it)) }
                }
                is AgentStreamEvent.ToolCallStarted -> {
                    val index = start()
                    val id = event.callId ?: "part-$index"
                    tool = id to event.name
                    add(StreamingDelta.ToolCallDelta(index, id, event.name, event.initialInput.orEmpty()))
                }
                is AgentStreamEvent.TextDelta -> phase?.let { phase ->
                    append(event.slot, event.delta, false) { index, text -> StreamingDelta.MessageDelta(index, phase, text) }
                }
                is AgentStreamEvent.TextReplace -> phase?.let { phase ->
                    append(event.slot, event.text, true) { index, text -> StreamingDelta.MessageDelta(index, phase, text) }
                }
                is AgentStreamEvent.ReasoningDelta -> append(event.slot, event.delta, false) { index, text ->
                    StreamingDelta.ReasoningDelta(index, text)
                }
                is AgentStreamEvent.ReasoningReplace -> append(event.slot, event.text, true) { index, text ->
                    StreamingDelta.ReasoningDelta(index, text)
                }
                is AgentStreamEvent.ToolInputDelta -> tool?.let { (id, name) ->
                    part?.let { add(StreamingDelta.ToolCallDelta(it, id, name, event.delta)) }
                }
                AgentStreamEvent.PartEnded -> end()
                is AgentStreamEvent.ToolStatusChanged, is AgentStreamEvent.UnknownItem -> Unit
            }
        }
    }
}

/**
 * Live edges supplied directly by the Turn/AskUser producers at commit/release points rather than
 * reconstructed by reverse-querying durable rows on every head update.
 */
public sealed interface CloudNotificationHookEvent {
    public val agentId: AgentId
    public val revertClock: RevertClock
    public val isTerminal: Boolean

    public data class TurnCompleted(
        override val agentId: AgentId,
        override val revertClock: RevertClock,
        public val commitIndex: Int,
        public val ordinal: Int,
        public val message: StableAssistantMessage? = null,
    ) : CloudNotificationHookEvent {
        override val isTerminal: Boolean get() = true
    }

    public data class AskUserCreated(
        override val agentId: AgentId,
        override val revertClock: RevertClock,
        public val askId: AskId,
        public val entry: AskUserEntry? = null,
    ) : CloudNotificationHookEvent {
        override val isTerminal: Boolean get() = false
    }

    /** Live failure from turn execution. */
    public data class TurnFailed(
        override val agentId: AgentId,
        override val revertClock: RevertClock,
        public val error: TurnError,
    ) : CloudNotificationHookEvent {
        override val isTerminal: Boolean get() = true
    }
}
